package com.epod.reader.ui.screens

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkAnimatedFullScreenModal
import com.epod.eink.ui.components.EInkToastHost
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.reader.data.content.ViewerHighResImage
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.FootnoteDefinition
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.ui.PendingExternalShareEvent
import com.epod.reader.ui.ReaderImageLoadContext
import com.epod.reader.ui.ReaderReturnAnchor
import com.epod.reader.ui.ReaderShareSheetState
import com.epod.reader.ui.RemoteProgressSyncSheetState
import com.epod.reader.ui.WordLookupSheetState
import com.epod.reader.ui.components.tryOpenExternalUrl
import com.epod.reader.ui.components.tryShareArticleUrl

@Composable
internal fun BoxScope.ReaderOverlaysHost(
    context: Context,
    density: Density,
    parsedDocument: ParsedDocument?,
    nonEInkMode: Boolean,
    formatting: ReaderFormatting,
    readingFontSelection: EInkFontSelection,
    userFonts: List<EInkFontFamily>,
    canOpenExternalUrls: Boolean,
    symHorizontalCutoutDp: Dp,
    effectiveCutoutInsets: DisplayCutoutInsets,
    isFinalPageActionBarVisible: Boolean,
    footnoteReturnAnchor: ReaderReturnAnchor?,
    activeFootnote: FootnoteDefinition?,
    activeFootnotePage: Int,
    effectiveActiveImageAlt: ImageAltText?,
    activeTableBlockIndex: Int?,
    activeTableColPage: Int,
    activeTableRowPage: Int,
    activeTablePinFirstColumn: Boolean,
    activeTableTitle: String?,
    activeImageBlockIndex: Int? = null,
    activeImageColPage: Int = 0,
    activeImageRowPage: Int = 0,
    activeImageTitle: String? = null,
    selectedLinkUrl: String?,
    shareSheetState: ReaderShareSheetState? = null,
    pendingExternalShare: PendingExternalShareEvent? = null,
    wordLookupSheet: WordLookupSheetState? = null,
    remoteProgressSyncSheet: RemoteProgressSyncSheetState? = null,
    toastMessage: String?,
    showFormattingSheet: Boolean,
    isFormattingSheetMounted: Boolean,
    isFootnoteSheetMounted: Boolean,
    isTableModalMounted: Boolean,
    isImageModalMounted: Boolean = false,
    isWordLookupSheetMounted: Boolean = false,
    isShareSheetMounted: Boolean = false,
    isRemoteProgressSyncSheetMounted: Boolean = false,
    onFootnoteSheetMountedChanged: (Boolean) -> Unit,
    onTableModalMountedChanged: (Boolean) -> Unit,
    onImageModalMountedChanged: (Boolean) -> Unit = {},
    onWordLookupSheetMountedChanged: (Boolean) -> Unit = {},
    onShareSheetMountedChanged: (Boolean) -> Unit = {},
    onRemoteProgressSyncSheetMountedChanged: (Boolean) -> Unit = {},
    onReturnFromFootnoteJump: () -> Unit,
    onDismissFootnoteReturnAnchor: () -> Unit,
    onSetFootnotePage: (Int) -> Unit,
    onSetFootnoteTotalPages: (Int) -> Unit,
    onJumpToActiveFootnote: () -> Unit,
    onOpenLinkActionSheet: (String) -> Unit,
    onDismissLinkActionSheet: () -> Unit,
    onSaveLinkToLater: (String) -> Unit,
    onDismissShareSheet: () -> Unit = {},
    onShareActiveOriginalLink: () -> Unit = {},
    onShareActivePublicLink: () -> Unit = {},
    onRevokeActivePublicLink: () -> Unit = {},
    onPublicShareLinkCopied: () -> Unit = {},
    onConsumePendingExternalShare: (Long, Boolean) -> Unit = { _, _ -> },
    onOpenFootnote: (String) -> Unit,
    onDismissFootnote: () -> Unit,
    onJumpToBacklink: (Int, Int) -> Unit,
    onSetTableColPage: (Int) -> Unit,
    onSetTableRowPage: (Int) -> Unit,
    onToggleTablePinFirstColumn: () -> Unit,
    onSetTableViewerPageBounds: (Int, Int) -> Unit,
    onDismissTableViewer: () -> Unit,
    onSetImageColPage: (Int) -> Unit = {},
    onSetImageRowPage: (Int) -> Unit = {},
    onSetImageViewerPageBounds: (Int, Int) -> Unit = { _, _ -> },
    onDismissImageViewer: () -> Unit = {},
    peekInlineImageBitmap: (String) -> Bitmap? = { null },
    loadInlineImageBitmap: suspend (String) -> Bitmap? = { null },
    peekInlineImageRegionBitmap: (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap? = { _, _, _, _, _, _, _, _, _ -> null },
    loadInlineImageRegionBitmap: suspend (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap? = { _, _, _, _, _, _, _, _, _ -> null },
    peekViewerImageBitmap: (String) -> Bitmap? = peekInlineImageBitmap,
    loadViewerImageBitmap: suspend (String) -> Bitmap? = loadInlineImageBitmap,
    loadViewerHighResImage: suspend (DocBlock.ImageBlock) -> ViewerHighResImage? = { null },
    onDismissImageAlt: () -> Unit,
    onExplainWordOnline: () -> Unit = {},
    onDismissWordLookup: () -> Unit = {},
    onJumpToRemoteProgress: () -> Unit = {},
    onDismissRemoteProgressSyncSheet: () -> Unit = {},
    onDismissToast: () -> Unit,
    imageLoadContext: ReaderImageLoadContext = ReaderImageLoadContext(),
) {
    val latestOnConsumePendingExternalShare by rememberUpdatedState(onConsumePendingExternalShare)
    LaunchedEffect(pendingExternalShare?.seq) {
        val event = pendingExternalShare ?: return@LaunchedEffect
        val launched = tryShareArticleUrl(
            context = context,
            title = event.title,
            rawUrl = event.url,
        )
        latestOnConsumePendingExternalShare(event.seq, launched)
    }

    if (footnoteReturnAnchor != null &&
        activeFootnote == null &&
        !isFootnoteSheetMounted &&
        activeTableBlockIndex == null &&
        !isTableModalMounted &&
        activeImageBlockIndex == null &&
        !isImageModalMounted &&
        selectedLinkUrl == null &&
        shareSheetState == null &&
        !isShareSheetMounted &&
        effectiveActiveImageAlt == null &&
        wordLookupSheet == null &&
        !isWordLookupSheetMounted &&
        remoteProgressSyncSheet == null &&
        !isRemoteProgressSyncSheetMounted &&
        !showFormattingSheet &&
        !isFormattingSheetMounted
    ) {
        val returnPillBottomPad = when {
            !toastMessage.isNullOrBlank() -> if (isFinalPageActionBarVisible) 136.dp else 90.dp
            isFinalPageActionBarVisible -> 96.dp
            else -> 44.dp
        }
        ReaderFootnoteReturnPill(
            returnAnchor = footnoteReturnAnchor,
            onReturnToText = onReturnFromFootnoteJump,
            onDismissReturn = onDismissFootnoteReturnAnchor,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(
                    start = 16.dp + symHorizontalCutoutDp,
                    end = 16.dp + symHorizontalCutoutDp,
                    bottom = returnPillBottomPad,
                ),
        )
    }

    EInkAnimatedBottomSheet(
        value = activeFootnote,
        onDismiss = onDismissFootnote,
        onMountedChanged = onFootnoteSheetMountedChanged,
    ) { footnote ->
        ReaderFootnoteBox(
            footnote = footnote,
            currentPage = activeFootnotePage,
            nonEInkMode = nonEInkMode,
            formatting = formatting,
            readingFontSelection = readingFontSelection,
            userFonts = userFonts,
            horizontalCutoutInset = symHorizontalCutoutDp,
            onPageChange = onSetFootnotePage,
            onTotalPagesChanged = onSetFootnoteTotalPages,
            onJumpToNote = onJumpToActiveFootnote,
            onClickExternalUrl = { url ->
                if (!nonEInkMode) {
                    onOpenLinkActionSheet(url)
                } else {
                    tryOpenExternalUrl(context, url)
                }
            },
            onDismiss = onDismissFootnote,
            hostedInSheet = true,
        )
    }

    val shownImageAlt = effectiveActiveImageAlt
    if (shownImageAlt != null) {
        ReaderImageAltBox(
            imageAlt = shownImageAlt,
            formatting = formatting,
            readingFontSelection = readingFontSelection,
            userFonts = userFonts,
            horizontalCutoutInset = symHorizontalCutoutDp,
            onDismiss = onDismissImageAlt,
        )
    }

    val activeTableIdx = activeTableBlockIndex
    val activeTableBlock = activeTableIdx?.let { idx ->
        parsedDocument?.blocks?.getOrNull(idx) as? DocBlock.TableBlock
    }
    val activeTableModalPayload = activeTableBlock?.let { tableBlock ->
        (activeTableIdx ?: 0) to tableBlock
    }
    val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
    val liveStatusBarTopDp = if (isKompaktPreview) {
        0.dp
    } else {
        with(density) { WindowInsets.statusBars.getTop(density).toDp() }
    }
    val tableTopInsetDp = maxOf(
        with(density) { effectiveCutoutInsets.topPx.toDp() },
        liveStatusBarTopDp,
    )
    EInkAnimatedFullScreenModal(
        value = activeTableModalPayload,
        onDismiss = onDismissTableViewer,
        onMountedChanged = onTableModalMountedChanged,
    ) { (_, tableBlock) ->
        ReaderTableViewerSheet(
            table = tableBlock,
            titleLabel = activeTableTitle,
            colPage = activeTableColPage,
            rowPage = activeTableRowPage,
            pinFirstColumn = activeTablePinFirstColumn,
            nonEInkMode = nonEInkMode,
            formatting = formatting,
            userFonts = userFonts,
            horizontalCutoutInset = symHorizontalCutoutDp,
            topCutoutInset = tableTopInsetDp,
            bottomCutoutInset = with(density) { effectiveCutoutInsets.bottomPx.toDp() },
            canOpenExternalUrls = canOpenExternalUrls,
            allowLinkActionSheetWithoutBrowser = !nonEInkMode,
            onColPageChange = onSetTableColPage,
            onRowPageChange = onSetTableRowPage,
            onTogglePinFirstColumn = onToggleTablePinFirstColumn,
            onReportPageBounds = onSetTableViewerPageBounds,
            onOpenFootnote = onOpenFootnote,
            onJumpToBacklink = onJumpToBacklink,
            onOpenLink = { url ->
                if (!nonEInkMode) {
                    onOpenLinkActionSheet(url)
                } else {
                    tryOpenExternalUrl(context, url)
                }
            },
            onDismiss = onDismissTableViewer,
            hostedInModal = true,
        )
    }

    val activeImageIdx = activeImageBlockIndex
    val activeImageBlock = activeImageIdx?.let { idx ->
        parsedDocument?.blocks?.getOrNull(idx) as? DocBlock.ImageBlock
    }
    val activeImageModalPayload = activeImageBlock?.let { imageBlock ->
        (activeImageIdx ?: 0) to imageBlock
    }
    EInkAnimatedFullScreenModal(
        value = activeImageModalPayload,
        onDismiss = onDismissImageViewer,
        onMountedChanged = onImageModalMountedChanged,
    ) { (_, imageBlock) ->
        ReaderImageViewerSheet(
            image = imageBlock,
            titleLabel = activeImageTitle,
            colPage = activeImageColPage,
            rowPage = activeImageRowPage,
            nonEInkMode = nonEInkMode,
            horizontalCutoutInset = symHorizontalCutoutDp,
            topCutoutInset = tableTopInsetDp,
            bottomCutoutInset = with(density) { effectiveCutoutInsets.bottomPx.toDp() },
            onColPageChange = onSetImageColPage,
            onRowPageChange = onSetImageRowPage,
            onReportPageBounds = onSetImageViewerPageBounds,
            peekInlineImageBitmap = peekInlineImageBitmap,
            loadInlineImageBitmap = loadInlineImageBitmap,
            peekInlineImageRegionBitmap = peekInlineImageRegionBitmap,
            loadInlineImageRegionBitmap = loadInlineImageRegionBitmap,
            peekViewerImageBitmap = peekViewerImageBitmap,
            loadViewerImageBitmap = loadViewerImageBitmap,
            loadViewerHighResImage = loadViewerHighResImage,
            onDismiss = onDismissImageViewer,
            hostedInModal = true,
            formatting = formatting,
            readingFontSelection = readingFontSelection,
            userFonts = userFonts,
            imageLoadContext = imageLoadContext,
        )
    }

    EInkAnimatedBottomSheet(
        value = wordLookupSheet,
        onDismiss = onDismissWordLookup,
        onMountedChanged = onWordLookupSheetMountedChanged,
    ) { lookup ->
        WordLookupSheet(
            state = lookup,
            onExplainOnline = onExplainWordOnline,
            onDismiss = onDismissWordLookup,
            horizontalCutoutInset = symHorizontalCutoutDp,
            hostedInSheet = true,
            nonEInkMode = nonEInkMode,
        )
    }

    if (!nonEInkMode && selectedLinkUrl != null) {
        var linkBrowserError by remember(selectedLinkUrl) { mutableStateOf<String?>(null) }
        ReaderLinkActionSheet(
            url = selectedLinkUrl,
            horizontalCutoutInset = symHorizontalCutoutDp,
            browserErrorMessage = linkBrowserError,
            onSaveToLater = { onSaveLinkToLater(selectedLinkUrl) },
            onOpenInBrowser = {
                if (tryOpenExternalUrl(context, selectedLinkUrl)) {
                    onDismissLinkActionSheet()
                } else {
                    linkBrowserError = "No browser app found on this device."
                }
            },
            onDismiss = onDismissLinkActionSheet,
        )
    }

    val clipboardManager = LocalClipboardManager.current
    EInkAnimatedBottomSheet(
        value = shareSheetState,
        onDismiss = onDismissShareSheet,
        onMountedChanged = onShareSheetMountedChanged,
    ) { sheet ->
        ReaderShareActionSheet(
            state = sheet,
            horizontalCutoutInset = symHorizontalCutoutDp,
            onShareOriginal = onShareActiveOriginalLink,
            onSharePublicLink = onShareActivePublicLink,
            onCopyPublicLink = { url ->
                clipboardManager.setText(AnnotatedString(url))
                onPublicShareLinkCopied()
            },
            onRevokePublicLink = onRevokeActivePublicLink,
            onDismiss = onDismissShareSheet,
            hostedInSheet = true,
        )
    }

    EInkAnimatedBottomSheet(
        value = remoteProgressSyncSheet,
        onDismiss = onDismissRemoteProgressSyncSheet,
        onMountedChanged = onRemoteProgressSyncSheetMountedChanged,
    ) { sheet ->
        RemoteProgressSyncSheet(
            state = sheet,
            horizontalCutoutInset = symHorizontalCutoutDp,
            onJumpToRemoteProgress = onJumpToRemoteProgress,
            onDismiss = onDismissRemoteProgressSyncSheet,
            hostedInSheet = true,
        )
    }

    val toastBottomPad = if (isFinalPageActionBarVisible) {
        96.dp
    } else {
        44.dp
    }
    EInkToastHost(
        message = toastMessage,
        maxLines = 2,
        onClick = onDismissToast,
        clickContentDescription = "Dismiss notification",
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(
                start = 16.dp + symHorizontalCutoutDp,
                end = 16.dp + symHorizontalCutoutDp,
                bottom = toastBottomPad,
            ),
    )
}
