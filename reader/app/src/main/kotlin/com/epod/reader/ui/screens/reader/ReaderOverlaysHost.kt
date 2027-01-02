package com.epod.reader.ui.screens

import android.content.Context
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
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.ui.components.tryOpenExternalUrl
import com.epod.reader.ui.components.tryShareArticleUrl

@Composable
internal fun BoxScope.ReaderOverlaysHost(
    context: Context,
    density: Density,
    docInputs: ReaderDocumentInputs,
    formattingInputs: ReaderFormattingInputs,
    overlayInputs: ReaderOverlayInputs,
    mediaInputs: ReaderMediaAndChromeInputs,
    callbacks: ReaderActionCallbacks,
    mountedState: ReaderOverlaysMountedState,
    canOpenExternalUrls: Boolean,
    symHorizontalCutoutDp: Dp,
    effectiveCutoutInsets: DisplayCutoutInsets,
    isFinalPageActionBarVisible: Boolean,
    effectiveActiveImageAlt: ImageAltText?,
    onDismissImageAlt: () -> Unit,
) {
    val nonEInkMode = formattingInputs.nonEInkMode
    val formatting = formattingInputs.formatting
    val readingFontSelection = formattingInputs.readingFontSelection
    val userFonts = formattingInputs.userFonts
    val latestOnConsumePendingExternalShare by rememberUpdatedState(callbacks.onConsumePendingExternalShare)
    LaunchedEffect(overlayInputs.pendingExternalShare?.seq) {
        val event = overlayInputs.pendingExternalShare ?: return@LaunchedEffect
        val launched = tryShareArticleUrl(
            context = context,
            title = event.title,
            rawUrl = event.url,
        )
        latestOnConsumePendingExternalShare(event.seq, launched)
    }

    if (overlayInputs.footnoteReturnAnchor != null &&
        overlayInputs.activeFootnote == null &&
        !mountedState.isFootnoteSheetMounted &&
        overlayInputs.activeTableBlockIndex == null &&
        !mountedState.isTableModalMounted &&
        overlayInputs.activeImageBlockIndex == null &&
        !mountedState.isImageModalMounted &&
        overlayInputs.selectedLinkUrl == null &&
        overlayInputs.shareSheetState == null &&
        !mountedState.isShareSheetMounted &&
        effectiveActiveImageAlt == null &&
        overlayInputs.wordLookupSheet == null &&
        !mountedState.isWordLookupSheetMounted &&
        overlayInputs.remoteProgressSyncSheet == null &&
        !mountedState.isRemoteProgressSyncSheetMounted &&
        !overlayInputs.showFormattingSheet &&
        !mountedState.isFormattingSheetMounted
    ) {
        val returnPillBottomPad = when {
            !mediaInputs.toastMessage.isNullOrBlank() -> if (isFinalPageActionBarVisible) 136.dp else 90.dp
            isFinalPageActionBarVisible -> 96.dp
            else -> 44.dp
        }
        ReaderFootnoteReturnPill(
            returnAnchor = overlayInputs.footnoteReturnAnchor,
            onReturnToText = callbacks.onReturnFromFootnoteJump,
            onDismissReturn = callbacks.onDismissFootnoteReturnAnchor,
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
        value = overlayInputs.activeFootnote,
        onDismiss = callbacks.onDismissFootnote,
        onMountedChanged = mountedState.onFootnoteSheetMountedChanged,
    ) { footnote ->
        ReaderFootnoteBox(
            footnote = footnote,
            currentPage = overlayInputs.activeFootnotePage,
            nonEInkMode = nonEInkMode,
            formatting = formatting,
            readingFontSelection = readingFontSelection,
            userFonts = userFonts,
            horizontalCutoutInset = symHorizontalCutoutDp,
            onPageChange = callbacks.onSetFootnotePage,
            onTotalPagesChanged = callbacks.onSetFootnoteTotalPages,
            onJumpToNote = callbacks.onJumpToActiveFootnote,
            onClickExternalUrl = { url ->
                if (!nonEInkMode) {
                    callbacks.onOpenLinkActionSheet(url)
                } else {
                    tryOpenExternalUrl(context, url)
                }
            },
            onDismiss = callbacks.onDismissFootnote,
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

    val activeTableIdx = overlayInputs.activeTableBlockIndex
    val activeTableBlock = activeTableIdx?.let { idx ->
        docInputs.parsedDocument?.blocks?.getOrNull(idx) as? DocBlock.TableBlock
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
        onDismiss = callbacks.onDismissTableViewer,
        onMountedChanged = mountedState.onTableModalMountedChanged,
    ) { (_, tableBlock) ->
        ReaderTableViewerSheet(
            table = tableBlock,
            titleLabel = overlayInputs.activeTableTitle,
            colPage = overlayInputs.activeTableColPage,
            rowPage = overlayInputs.activeTableRowPage,
            pinFirstColumn = overlayInputs.activeTablePinFirstColumn,
            nonEInkMode = nonEInkMode,
            formatting = formatting,
            userFonts = userFonts,
            horizontalCutoutInset = symHorizontalCutoutDp,
            topCutoutInset = tableTopInsetDp,
            bottomCutoutInset = with(density) { effectiveCutoutInsets.bottomPx.toDp() },
            canOpenExternalUrls = canOpenExternalUrls,
            allowLinkActionSheetWithoutBrowser = !nonEInkMode,
            onColPageChange = callbacks.onSetTableColPage,
            onRowPageChange = callbacks.onSetTableRowPage,
            onTogglePinFirstColumn = callbacks.onToggleTablePinFirstColumn,
            onReportPageBounds = callbacks.onSetTableViewerPageBounds,
            onOpenFootnote = callbacks.onOpenFootnote,
            onJumpToBacklink = callbacks.onJumpToBacklink,
            onOpenLink = { url ->
                if (!nonEInkMode) {
                    callbacks.onOpenLinkActionSheet(url)
                } else {
                    tryOpenExternalUrl(context, url)
                }
            },
            onDismiss = callbacks.onDismissTableViewer,
            hostedInModal = true,
        )
    }

    val activeImageIdx = overlayInputs.activeImageBlockIndex
    val activeImageBlock = activeImageIdx?.let { idx ->
        docInputs.parsedDocument?.blocks?.getOrNull(idx) as? DocBlock.ImageBlock
    }
    val activeImageModalPayload = activeImageBlock?.let { imageBlock ->
        (activeImageIdx ?: 0) to imageBlock
    }
    EInkAnimatedFullScreenModal(
        value = activeImageModalPayload,
        onDismiss = callbacks.onDismissImageViewer,
        onMountedChanged = mountedState.onImageModalMountedChanged,
    ) { (_, imageBlock) ->
        ReaderImageViewerSheet(
            image = imageBlock,
            titleLabel = overlayInputs.activeImageTitle,
            colPage = overlayInputs.activeImageColPage,
            rowPage = overlayInputs.activeImageRowPage,
            nonEInkMode = nonEInkMode,
            horizontalCutoutInset = symHorizontalCutoutDp,
            topCutoutInset = tableTopInsetDp,
            bottomCutoutInset = with(density) { effectiveCutoutInsets.bottomPx.toDp() },
            onColPageChange = callbacks.onSetImageColPage,
            onRowPageChange = callbacks.onSetImageRowPage,
            onReportPageBounds = callbacks.onSetImageViewerPageBounds,
            peekInlineImageBitmap = mediaInputs.peekInlineImageBitmap,
            loadInlineImageBitmap = mediaInputs.loadInlineImageBitmap,
            peekInlineImageRegionBitmap = mediaInputs.peekInlineImageRegionBitmap,
            loadInlineImageRegionBitmap = mediaInputs.loadInlineImageRegionBitmap,
            peekViewerImageBitmap = mediaInputs.peekViewerImageBitmap,
            loadViewerImageBitmap = mediaInputs.loadViewerImageBitmap,
            loadViewerHighResImage = mediaInputs.loadViewerHighResImage,
            onDismiss = callbacks.onDismissImageViewer,
            hostedInModal = true,
            formatting = formatting,
            readingFontSelection = readingFontSelection,
            userFonts = userFonts,
            imageLoadContext = mediaInputs.imageLoadContext,
        )
    }

    EInkAnimatedBottomSheet(
        value = overlayInputs.wordLookupSheet,
        onDismiss = callbacks.onDismissWordLookup,
        onMountedChanged = mountedState.onWordLookupSheetMountedChanged,
    ) { lookup ->
        WordLookupSheet(
            state = lookup,
            onExplainOnline = callbacks.onExplainWordOnline,
            onDismiss = callbacks.onDismissWordLookup,
            horizontalCutoutInset = symHorizontalCutoutDp,
            hostedInSheet = true,
            nonEInkMode = nonEInkMode,
        )
    }

    val selectedLinkUrl = overlayInputs.selectedLinkUrl
    if (!nonEInkMode && selectedLinkUrl != null) {
        var linkBrowserError by remember(selectedLinkUrl) { mutableStateOf<String?>(null) }
        ReaderLinkActionSheet(
            url = selectedLinkUrl,
            horizontalCutoutInset = symHorizontalCutoutDp,
            browserErrorMessage = linkBrowserError,
            onSaveToLater = { callbacks.onSaveLinkToLater(selectedLinkUrl) },
            onOpenInBrowser = {
                if (tryOpenExternalUrl(context, selectedLinkUrl)) {
                    callbacks.onDismissLinkActionSheet()
                } else {
                    linkBrowserError = "No browser app found on this device."
                }
            },
            onDismiss = callbacks.onDismissLinkActionSheet,
        )
    }

    val clipboardManager = LocalClipboardManager.current
    EInkAnimatedBottomSheet(
        value = overlayInputs.shareSheetState,
        onDismiss = callbacks.onDismissShareSheet,
        onMountedChanged = mountedState.onShareSheetMountedChanged,
    ) { sheet ->
        ReaderShareActionSheet(
            state = sheet,
            horizontalCutoutInset = symHorizontalCutoutDp,
            onShareOriginal = callbacks.onShareActiveOriginalLink,
            onSharePublicLink = callbacks.onShareActivePublicLink,
            onCopyPublicLink = { url ->
                clipboardManager.setText(AnnotatedString(url))
                callbacks.onPublicShareLinkCopied()
            },
            onRevokePublicLink = callbacks.onRevokeActivePublicLink,
            onDismiss = callbacks.onDismissShareSheet,
            hostedInSheet = true,
        )
    }

    EInkAnimatedBottomSheet(
        value = overlayInputs.remoteProgressSyncSheet,
        onDismiss = callbacks.onDismissRemoteProgressSyncSheet,
        onMountedChanged = mountedState.onRemoteProgressSyncSheetMountedChanged,
    ) { sheet ->
        RemoteProgressSyncSheet(
            state = sheet,
            horizontalCutoutInset = symHorizontalCutoutDp,
            onJumpToRemoteProgress = callbacks.onJumpToRemoteProgress,
            onDismiss = callbacks.onDismissRemoteProgressSyncSheet,
            hostedInSheet = true,
        )
    }

    val toastBottomPad = if (isFinalPageActionBarVisible) {
        96.dp
    } else {
        44.dp
    }
    EInkToastHost(
        message = mediaInputs.toastMessage,
        maxLines = 2,
        onClick = callbacks.onDismissToast,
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
