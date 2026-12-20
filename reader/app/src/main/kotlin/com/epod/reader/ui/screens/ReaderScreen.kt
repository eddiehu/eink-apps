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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkAnimatedFullScreenModal
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkCollapsibleChromeLayout
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.EInkToastHost
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkHorizontalSwipe
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.components.rememberEInkPickerState
import com.epod.eink.ui.components.rememberEInkScrollBarCollapseState
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.BookStatus
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.engine.DisplayCutoutInsets
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.FootnoteDefinition
import com.epod.reader.engine.ImageAltText
import com.epod.reader.engine.PARAGRAPH_GAP_EM
import com.epod.reader.engine.PageLayoutMetrics
import com.epod.reader.engine.PageWordHit
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.PublisherStyleOptions
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RenderedPage
import com.epod.reader.engine.XRayWordHitTester
import com.epod.reader.ui.ConfirmAction
import com.epod.reader.ui.ReaderReturnAnchor
import com.epod.reader.ui.WordLookupSheetState
import com.epod.reader.ui.components.PageTapHit
import com.epod.reader.ui.components.ReaderDrawPaints
import com.epod.reader.ui.components.ReaderPageView
import com.epod.reader.ui.components.canResolveHttpViewIntent
import com.epod.reader.ui.components.findPageImageAltAt
import com.epod.reader.ui.components.findPageTapHit
import com.epod.reader.ui.components.rememberReaderDrawPaints
import com.epod.reader.ui.components.tryOpenExternalUrl
import com.epod.reader.ui.components.tryShareArticleUrl
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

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
    val activeFootnote: FootnoteDefinition?,
    val activeFootnotePage: Int,
    val activeTableBlockIndex: Int?,
    val activeTableTitle: String?,
    val activeTableColPage: Int,
    val activeTableRowPage: Int,
    val activeTablePinFirstColumn: Boolean,
    val activeImageAlt: ImageAltText?,
    val wordLookupSheet: WordLookupSheetState?,
    val footnoteReturnAnchor: ReaderReturnAnchor?,
)

@Immutable
private data class ReaderMediaAndChromeInputs(
    val peekInlineImageBitmap: (String) -> Bitmap?,
    val loadInlineImageBitmap: suspend (String) -> Bitmap?,
    val loadAnimatedMediaFile: suspend (String, String?, String?) -> File?,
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
    val onOpenImageAlt: ((ImageAltText) -> Unit)?,
    val onDismissImageAlt: (() -> Unit)?,
    val onBookWordLongPressed: (PageWordHit) -> Unit,
    val onExplainWordOnline: () -> Unit,
    val onDismissWordLookup: () -> Unit,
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
    activeFootnote: FootnoteDefinition? = null,
    activeFootnotePage: Int = 0,
    activeTableBlockIndex: Int? = null,
    activeTableTitle: String? = null,
    activeTableColPage: Int = 0,
    activeTableRowPage: Int = 0,
    activeTablePinFirstColumn: Boolean = true,
    activeImageAlt: ImageAltText? = null,
    wordLookupSheet: WordLookupSheetState? = null,
    footnoteReturnAnchor: ReaderReturnAnchor? = null,
    readerJumpSeq: Long = 0L,
    cutoutInsets: DisplayCutoutInsets = DisplayCutoutInsets.ZERO,
    supportsDualPane: Boolean = false,
    isDualPane: Boolean = false,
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
    onOpenImageAlt: ((ImageAltText) -> Unit)? = null,
    onDismissImageAlt: (() -> Unit)? = null,
    onBookWordLongPressed: (PageWordHit) -> Unit = {},
    onExplainWordOnline: () -> Unit = {},
    onDismissWordLookup: () -> Unit = {},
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
    loadAnimatedMediaFile: suspend (String, String?, String?) -> File? = { _, _, _ -> null },
    showFetchFullArticle: Boolean = false,
    isFetchingFullArticle: Boolean = false,
    onFetchFullArticle: () -> Unit = {},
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
            activeFootnote = activeFootnote,
            activeFootnotePage = activeFootnotePage,
            activeTableBlockIndex = activeTableBlockIndex,
            activeTableTitle = activeTableTitle,
            activeTableColPage = activeTableColPage,
            activeTableRowPage = activeTableRowPage,
            activeTablePinFirstColumn = activeTablePinFirstColumn,
            activeImageAlt = activeImageAlt,
            wordLookupSheet = wordLookupSheet,
            footnoteReturnAnchor = footnoteReturnAnchor,
        ),
        mediaInputs = ReaderMediaAndChromeInputs(
            peekInlineImageBitmap = peekInlineImageBitmap,
            loadInlineImageBitmap = loadInlineImageBitmap,
            loadAnimatedMediaFile = loadAnimatedMediaFile,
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
            onOpenImageAlt = onOpenImageAlt,
            onDismissImageAlt = onDismissImageAlt,
            onBookWordLongPressed = onBookWordLongPressed,
            onExplainWordOnline = onExplainWordOnline,
            onDismissWordLookup = onDismissWordLookup,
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
    LaunchedEffect(overlayInputs.activeFootnote?.id) {
        pickerState.dismiss()
    }
    LaunchedEffect(overlayInputs.activeTableBlockIndex) {
        pickerState.dismiss()
    }
    LaunchedEffect(overlayInputs.wordLookupSheet) {
        if (overlayInputs.wordLookupSheet != null) {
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
        overlayInputs.activeFootnote?.id,
        overlayInputs.activeTableBlockIndex,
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
        var isWordLookupSheetMounted by remember { mutableStateOf(overlayInputs.wordLookupSheet != null) }
        var canSwipeDismissFormatting by remember { mutableStateOf(true) }
        if (overlayInputs.showFormattingSheet) isFormattingSheetMounted = true
        if (overlayInputs.activeFootnote != null) isFootnoteSheetMounted = true
        if (overlayInputs.activeTableBlockIndex != null) isTableModalMounted = true
        if (overlayInputs.wordLookupSheet != null) isWordLookupSheetMounted = true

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
                        if (overlayInputs.activeTableBlockIndex != null) {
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
                            onShare = shareableArticleUrl?.let { url ->
                                {
                                    tryShareArticleUrl(
                                        context = context,
                                        title = docInputs.doc?.title.orEmpty(),
                                        rawUrl = url,
                                    )
                                }
                            },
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
                            effectiveActiveImageAlt = effectiveActiveImageAlt,
                            wordLookupSheet = overlayInputs.wordLookupSheet,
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
                            onOpenImageAlt = openImageAltHandler,
                            onDismissImageAlt = dismissImageAltHandler,
                            onBookWordLongPressed = callbacks.onBookWordLongPressed,
                            onDismissWordLookup = callbacks.onDismissWordLookup,
                            peekInlineImageBitmap = mediaInputs.peekInlineImageBitmap,
                            loadInlineImageBitmap = mediaInputs.loadInlineImageBitmap,
                            loadAnimatedMediaFile = mediaInputs.loadAnimatedMediaFile,
                            onConfirmPendingAction = callbacks.onConfirmPendingAction,
                            onMarkFeedUnseen = callbacks.onMarkFeedUnseen,
                            onToggleFavorite = callbacks.onToggleFavorite,
                            onFetchFullArticle = callbacks.onFetchFullArticle,
                        )
                    }

                    else -> {
                        val activePaginated = checkNotNull(activeContinuousPaginated)
                        val listState = checkNotNull(continuousListState)
                        var activeScrollAnchor by remember(
                            activePaginated.docId,
                            activePaginated.contentStamp,
                            isPaginated,
                        ) {
                            mutableStateOf<ContinuousScrollAnchor?>(null)
                        }
                        var suppressAnchorCapture by remember(
                            activePaginated.docId,
                            activePaginated.contentStamp,
                            isPaginated,
                        ) {
                            mutableStateOf(false)
                        }
                        var hasUserScrolledSinceRestore by remember(
                            activePaginated.docId,
                            activePaginated.contentStamp,
                            isPaginated,
                        ) {
                            mutableStateOf(false)
                        }
                        var lastReportedScrollPage by remember(
                            activePaginated.docId,
                            activePaginated.contentStamp,
                            isPaginated,
                        ) {
                            mutableIntStateOf(-1)
                        }
                        var lastHandledJumpSeq by remember(
                            activePaginated.docId,
                            activePaginated.contentStamp,
                            isPaginated,
                        ) {
                            mutableLongStateOf(docInputs.readerJumpSeq)
                        }
                        val latestCurrentPage by rememberUpdatedState(docInputs.currentPage)
                        val latestParsedDocument by rememberUpdatedState(docInputs.parsedDocument)
                        val latestContinuousPageMetrics by rememberUpdatedState(continuousPageMetrics)
                        val latestReaderJumpSeq by rememberUpdatedState(docInputs.readerJumpSeq)
                        val latestOnScrollPageChanged by rememberUpdatedState(callbacks.onScrollPageChanged)
                        val latestShowOverlay by rememberUpdatedState(overlayInputs.showOverlay)
                        val latestShowFormattingSheet by rememberUpdatedState(overlayInputs.showFormattingSheet)
                        val latestSelectedLinkUrl by rememberUpdatedState(overlayInputs.selectedLinkUrl)
                        val latestActiveFootnote by rememberUpdatedState(overlayInputs.activeFootnote)
                        val latestActiveTableBlockIndex by rememberUpdatedState(overlayInputs.activeTableBlockIndex)
                        val latestIsTopHeaderDocked by rememberUpdatedState(isTopHeaderDocked)
                        val latestLockOverlayExpanded by rememberUpdatedState(lockOverlayExpanded)
                        val latestNonEInkMode by rememberUpdatedState(formattingInputs.nonEInkMode)
                        val latestCanOpenExternalUrls by rememberUpdatedState(canOpenExternalUrls)
                        val latestOnToggleOverlay by rememberUpdatedState(callbacks.onToggleOverlay)
                        val toggleOverlayUnlessDockedCollapsed = {
                            if (!latestIsTopHeaderDocked || latestShowOverlay || latestLockOverlayExpanded) {
                                latestOnToggleOverlay()
                            }
                        }
                        val latestOnOpenLinkActionSheet by rememberUpdatedState(callbacks.onOpenLinkActionSheet)
                        val latestOnOpenFootnote by rememberUpdatedState(callbacks.onOpenFootnote)
                        val latestOnJumpToBacklink by rememberUpdatedState(callbacks.onJumpToBacklink)
                        val latestOnOpenTableViewer by rememberUpdatedState(callbacks.onOpenTableViewer)
                        val latestIsBook by rememberUpdatedState(docInputs.doc?.isBook == true)
                        val latestWordLookupSheet by rememberUpdatedState(overlayInputs.wordLookupSheet)
                        val latestOnBookWordLongPressed by rememberUpdatedState(callbacks.onBookWordLongPressed)
                        val latestOnDismissWordLookup by rememberUpdatedState(callbacks.onDismissWordLookup)
                        val wideTableScrollOffsets = remember(
                            activePaginated.docId,
                            activePaginated.contentStamp,
                        ) {
                            mutableStateMapOf<Int, Int>()
                        }
                        val paints = rememberReaderDrawPaints(
                            inkArgb = colors.ink.toArgb(),
                            secondaryInkArgb = colors.inkSecondary.toArgb(),
                            accentArgb = colors.accent.toArgb(),
                            formatting = formattingInputs.formatting,
                        )
                        val scrollBottomPadDp = maxOf(
                            16.dp,
                            with(density) { activePaginated.layoutMetrics.outerBottomMarginPx.toDp() },
                        )
                        val scrollHorizPadDp = maxOf(
                            12.dp,
                            with(density) { activePaginated.layoutMetrics.outerHorizontalMarginPx.toDp() },
                            symHorizontalCutoutDp,
                        )

                        LaunchedEffect(activePaginated, isPaginated) {
                            val maxIdx = (activePaginated.pageCount - 1).coerceAtLeast(0)
                            if (latestReaderJumpSeq != lastHandledJumpSeq) {
                                activeScrollAnchor = null
                                lastHandledJumpSeq = latestReaderJumpSeq
                            }
                            lastReportedScrollPage = latestCurrentPage.coerceIn(0, maxIdx)
                            val anchor = activeScrollAnchor
                            val parsed = latestParsedDocument
                            val target = if (anchor != null && parsed != null) {
                                resolveContinuousScrollTarget(
                                    parsed = parsed,
                                    paginated = activePaginated,
                                    pageMetrics = latestContinuousPageMetrics,
                                    anchor = anchor,
                                )
                            } else {
                                ContinuousScrollTarget(
                                    pageIndex = latestCurrentPage.coerceIn(0, maxIdx),
                                    scrollOffsetPx = 0,
                                )
                            }
                            val targetItemIndex = if (target.pageIndex == 0 && target.scrollOffsetPx == 0) {
                                0
                            } else {
                                target.pageIndex + continuousPageIndexOffset
                            }
                            suppressAnchorCapture = true
                            try {
                                if (listState.firstVisibleItemIndex != targetItemIndex ||
                                    listState.firstVisibleItemScrollOffset != target.scrollOffsetPx
                                ) {
                                    listState.scrollToItem(targetItemIndex, target.scrollOffsetPx)
                                    withFrameNanos { }
                                }
                            } finally {
                                suppressAnchorCapture = false
                            }
                            hasUserScrolledSinceRestore = false
                            snapshotFlow {
                                val suppressed = suppressAnchorCapture
                                val visiblePage = if (suppressed) {
                                    null
                                } else {
                                    computeVisibleReaderPageIndex(
                                        visibleItems = listState.layoutInfo.visibleItemsInfo.mapNotNull { item ->
                                            val pageIdx = item.index - continuousPageIndexOffset
                                            if (pageIdx in 0 until activePaginated.pageCount) {
                                                VisiblePageItemBounds(index = pageIdx, offset = item.offset, size = item.size)
                                            } else {
                                                null
                                            }
                                        },
                                        viewportStartOffset = listState.layoutInfo.viewportStartOffset,
                                        viewportEndOffset = listState.layoutInfo.viewportEndOffset,
                                        canScrollForward = listState.canScrollForward,
                                        pageCount = activePaginated.pageCount,
                                    )
                                }
                                Triple(
                                    suppressed to (listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset),
                                    listState.isScrollInProgress,
                                    visiblePage,
                                )
                            }
                                .distinctUntilChanged()
                                .collect { (suppressedAndPos, isScrolling, visiblePage) ->
                                    val (suppressed, scrollPos) = suppressedAndPos
                                    if (suppressed) return@collect
                                    if (isScrolling) {
                                        hasUserScrolledSinceRestore = true
                                    }
                                    if (hasUserScrolledSinceRestore) {
                                        latestParsedDocument?.let { curParsed ->
                                            val adjustedPageIdx = (scrollPos.first - continuousPageIndexOffset)
                                                .coerceAtLeast(0)
                                            val adjustedOffsetPx = if (scrollPos.first < continuousPageIndexOffset) {
                                                0
                                            } else {
                                                scrollPos.second
                                            }
                                            activeScrollAnchor = captureContinuousScrollAnchor(
                                                parsed = curParsed,
                                                paginated = activePaginated,
                                                pageMetrics = latestContinuousPageMetrics,
                                                firstVisibleItemIndex = adjustedPageIdx,
                                                firstVisibleItemScrollOffsetPx = adjustedOffsetPx,
                                            )
                                        }
                                    }
                                    if (visiblePage != null && visiblePage != latestCurrentPage && visiblePage != lastReportedScrollPage) {
                                        lastReportedScrollPage = visiblePage
                                        latestOnScrollPageChanged(visiblePage)
                                    }
                                }
                        }

                        LaunchedEffect(docInputs.currentPage, docInputs.readerJumpSeq, activePaginated, isPaginated) {
                            val maxIdx = (activePaginated.pageCount - 1).coerceAtLeast(0)
                            val target = docInputs.currentPage.coerceIn(0, maxIdx)
                            val targetItemIndex = if (target == 0) 0 else target + continuousPageIndexOffset
                            val jumpTriggered = docInputs.readerJumpSeq != lastHandledJumpSeq
                            if ((target != lastReportedScrollPage || jumpTriggered) &&
                                (!listState.isScrollInProgress || jumpTriggered)
                            ) {
                                activeScrollAnchor = null
                                hasUserScrolledSinceRestore = false
                                lastReportedScrollPage = target
                                lastHandledJumpSeq = docInputs.readerJumpSeq
                                suppressAnchorCapture = true
                                try {
                                    listState.scrollToItem(targetItemIndex)
                                    withFrameNanos { }
                                } finally {
                                    suppressAnchorCapture = false
                                }
                            }
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(Unit) {
                                    detectTapGestures {
                                        if (latestActiveImageAlt != null) {
                                            dismissImageAltHandler()
                                        } else if (latestWordLookupSheet != null) {
                                            latestOnDismissWordLookup()
                                        } else {
                                            toggleOverlayUnlessDockedCollapsed()
                                        }
                                    }
                                },
                        ) {
                            LazyColumn(
                                state = listState,
                                contentPadding = PaddingValues(top = chromePadding.calculateTopPadding()),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                if (showIncompletePrevChapterButton) {
                                    item(key = "prev_chapter_button") {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(
                                                    start = scrollHorizPadDp,
                                                    end = scrollHorizPadDp,
                                                    top = 8.dp,
                                                    bottom = 4.dp,
                                                ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            EInkButton(
                                                text = "Previous chapter",
                                                contentDescription = "Previous chapter",
                                                onClick = callbacks.onPrevChapter,
                                                filled = false,
                                                minHeight = 40.dp,
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                                modifier = Modifier
                                                    .widthIn(max = 360.dp)
                                                    .fillMaxWidth(),
                                            )
                                        }
                                    }
                                }
                                itemsIndexed(
                                    items = activePaginated.pages,
                                    key = { index, _ -> "page_$index" },
                                ) { index, page ->
                                    if (page.items.isEmpty() && index > 0) {
                                        Spacer(modifier = Modifier.height(0.dp))
                                    } else {
                                        val pageMetrics = continuousPageMetrics[index]
                                        val trimTopPx = pageMetrics.trimTopPx
                                        val topGapPx = pageMetrics.topGapPx
                                        val pageContentHeightPx = pageMetrics.contentHeightPx
                                        Column(modifier = Modifier.fillMaxWidth()) {
                                            if (topGapPx > 0) {
                                                Spacer(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .height(with(density) { topGapPx.toDp() }),
                                                )
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(with(density) { pageContentHeightPx.toDp() })
                                                    .clipToBounds()
                                                    .pointerInput(
                                                        page,
                                                        trimTopPx,
                                                        linkHorizontalSlopPx,
                                                        linkVerticalSlopPx,
                                                        footnoteHorizontalSlopPx,
                                                        footnoteVerticalSlopPx,
                                                    ) {
                                                        detectTapGestures(
                                                            onLongPress = { offset ->
                                                                if (!latestShowOverlay &&
                                                                    !latestShowFormattingSheet &&
                                                                    latestSelectedLinkUrl == null &&
                                                                    latestActiveFootnote == null &&
                                                                    latestActiveTableBlockIndex == null &&
                                                                    latestActiveImageAlt == null &&
                                                                    latestWordLookupSheet == null
                                                                ) {
                                                                    val pageTapY = offset.y + trimTopPx
                                                                    val imageAlt = findPageImageAltAt(
                                                                        page = page,
                                                                        tapX = offset.x,
                                                                        tapY = pageTapY,
                                                                    )
                                                                    if (imageAlt != null) {
                                                                        openImageAltHandler(imageAlt)
                                                                    } else if (latestIsBook) {
                                                                        latestParsedDocument?.let { parsed ->
                                                                            XRayWordHitTester.findPageWordAt(
                                                                                page = page,
                                                                                parsedDoc = parsed,
                                                                                pageTapX = offset.x,
                                                                                pageTapY = pageTapY,
                                                                            )?.let(latestOnBookWordLongPressed)
                                                                        }
                                                                    }
                                                                }
                                                            },
                                                            onTap = { offset ->
                                                                if (latestActiveImageAlt != null) {
                                                                    dismissImageAltHandler()
                                                                    return@detectTapGestures
                                                                }
                                                                if (latestWordLookupSheet != null) {
                                                                    latestOnDismissWordLookup()
                                                                    return@detectTapGestures
                                                                }
                                                                if (!latestShowOverlay) {
                                                                    val hit = findPageTapHit(
                                                                        page = page,
                                                                        tapX = offset.x,
                                                                        tapY = offset.y + trimTopPx,
                                                                        horizontalSlopPx = linkHorizontalSlopPx,
                                                                        verticalSlopPx = linkVerticalSlopPx,
                                                                        footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
                                                                        footnoteVerticalSlopPx = footnoteVerticalSlopPx,
                                                                        includeExternalLinks = latestCanOpenExternalUrls || !latestNonEInkMode,
                                                                        density = density.density,
                                                                    )
                                                                    when (hit) {
                                                                        is PageTapHit.TableViewer -> {
                                                                            latestOnOpenTableViewer(hit.blockIndex)
                                                                            return@detectTapGestures
                                                                        }
                                                                        is PageTapHit.Footnote -> {
                                                                            latestOnOpenFootnote(hit.footnoteId)
                                                                            return@detectTapGestures
                                                                        }
                                                                        is PageTapHit.Backlink -> {
                                                                            latestOnJumpToBacklink(
                                                                                hit.targetBlockIndex,
                                                                                hit.targetCharOffset,
                                                                            )
                                                                            return@detectTapGestures
                                                                        }
                                                                        is PageTapHit.ExternalLink -> {
                                                                            if (!latestNonEInkMode && !hit.isArticleTitleLink) {
                                                                                latestOnOpenLinkActionSheet(hit.url)
                                                                                return@detectTapGestures
                                                                            }
                                                                            if (tryOpenExternalUrl(context, hit.url)) {
                                                                                return@detectTapGestures
                                                                            }
                                                                        }
                                                                        null -> Unit
                                                                    }
                                                                }
                                                                toggleOverlayUnlessDockedCollapsed()
                                                            },
                                                        )
                                                    },
                                            ) {
                                                ReaderPageView(
                                                    page = page,
                                                    trimTopPx = trimTopPx,
                                                    nonEInkMode = formattingInputs.nonEInkMode,
                                                    shouldPlayAnimation = shouldPlayAnimation,
                                                    canOpenExternalUrls = canOpenExternalUrls,
                                                    paints = paints,
                                                    peekInlineImageBitmap = mediaInputs.peekInlineImageBitmap,
                                                    loadInlineImageBitmap = mediaInputs.loadInlineImageBitmap,
                                                    loadAnimatedMediaFile = mediaInputs.loadAnimatedMediaFile,
                                                    modifier = Modifier.fillMaxSize(),
                                                    isScrollableMode = true,
                                                    wideTableScrollOffsets = wideTableScrollOffsets,
                                                    showOverlay = latestShowOverlay,
                                                    allowLinkActionSheetWithoutBrowser = !latestNonEInkMode,
                                                    onToggleOverlay = toggleOverlayUnlessDockedCollapsed,
                                                    onOpenTableViewer = latestOnOpenTableViewer,
                                                    onOpenFootnote = latestOnOpenFootnote,
                                                    onJumpToBacklink = latestOnJumpToBacklink,
                                                    onOpenLink = { url ->
                                                        if (!latestNonEInkMode) {
                                                            latestOnOpenLinkActionSheet(url)
                                                        } else {
                                                            tryOpenExternalUrl(context, url)
                                                        }
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                                if (docInputs.doc != null && activePaginated.pages.lastOrNull()?.isFinalPage == true) {
                                    item(key = "final_action_bar") {
                                        FinalPageInlineActionBar(
                                            doc = docInputs.doc,
                                            onCompleteAction = callbacks.onConfirmPendingAction,
                                            onMarkFeedUnseen = callbacks.onMarkFeedUnseen,
                                            onToggleFavorite = callbacks.onToggleFavorite,
                                            showFetchFullArticle = showFinalFetchFullArticle,
                                            isFetchingFullArticle = docInputs.isFetchingFullArticle,
                                            onFetchFullArticle = callbacks.onFetchFullArticle,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(
                                                    start = scrollHorizPadDp,
                                                    end = scrollHorizPadDp,
                                                    top = 16.dp,
                                                    bottom = scrollBottomPadDp,
                                                ),
                                        )
                                    }
                                } else if (showIncompleteNextChapterButton) {
                                    item(key = "next_chapter_button") {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(
                                                    start = scrollHorizPadDp,
                                                    end = scrollHorizPadDp,
                                                    top = 12.dp,
                                                    bottom = scrollBottomPadDp,
                                                ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            EInkButton(
                                                text = "Next chapter",
                                                contentDescription = "Next chapter",
                                                onClick = callbacks.onNextChapter,
                                                filled = false,
                                                minHeight = 40.dp,
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                                modifier = Modifier
                                                    .widthIn(max = 360.dp)
                                                    .fillMaxWidth(),
                                            )
                                        }
                                    }
                                } else {
                                    item(key = "scroll_bottom_spacer") {
                                        Spacer(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(scrollBottomPadDp),
                                        )
                                    }
                                }
                            }
                        }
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
            selectedLinkUrl = overlayInputs.selectedLinkUrl,
            wordLookupSheet = overlayInputs.wordLookupSheet,
            toastMessage = mediaInputs.toastMessage,
            showFormattingSheet = overlayInputs.showFormattingSheet,
            isFormattingSheetMounted = isFormattingSheetMounted,
            isFootnoteSheetMounted = isFootnoteSheetMounted,
            isTableModalMounted = isTableModalMounted,
            isWordLookupSheetMounted = isWordLookupSheetMounted,
            onFootnoteSheetMountedChanged = { isFootnoteSheetMounted = it },
            onTableModalMountedChanged = { isTableModalMounted = it },
            onWordLookupSheetMountedChanged = { isWordLookupSheetMounted = it },
            onReturnFromFootnoteJump = callbacks.onReturnFromFootnoteJump,
            onDismissFootnoteReturnAnchor = callbacks.onDismissFootnoteReturnAnchor,
            onSetFootnotePage = callbacks.onSetFootnotePage,
            onSetFootnoteTotalPages = callbacks.onSetFootnoteTotalPages,
            onJumpToActiveFootnote = callbacks.onJumpToActiveFootnote,
            onOpenLinkActionSheet = callbacks.onOpenLinkActionSheet,
            onDismissLinkActionSheet = callbacks.onDismissLinkActionSheet,
            onSaveLinkToLater = callbacks.onSaveLinkToLater,
            onOpenFootnote = callbacks.onOpenFootnote,
            onDismissFootnote = callbacks.onDismissFootnote,
            onJumpToBacklink = callbacks.onJumpToBacklink,
            onSetTableColPage = callbacks.onSetTableColPage,
            onSetTableRowPage = callbacks.onSetTableRowPage,
            onToggleTablePinFirstColumn = callbacks.onToggleTablePinFirstColumn,
            onSetTableViewerPageBounds = callbacks.onSetTableViewerPageBounds,
            onDismissTableViewer = callbacks.onDismissTableViewer,
            onDismissImageAlt = dismissImageAltHandler,
            onExplainWordOnline = callbacks.onExplainWordOnline,
            onDismissWordLookup = callbacks.onDismissWordLookup,
            onDismissToast = callbacks.onDismissToast,
        )
    }
    }
}
