package com.epod.reader.ui.screens

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.AnimatedImageDrawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.widget.ImageView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.engine.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.MarginPreset
import com.epod.reader.engine.PageSlice
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.ui.ConfirmAction
import com.epod.reader.ui.components.CheckmarkGlyph
import com.epod.reader.ui.components.EInkBackButton
import com.epod.reader.ui.components.EInkButton
import com.epod.reader.ui.components.EInkDivider
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.EInkIconButton
import com.epod.reader.ui.components.EInkTopBar
import com.epod.reader.ui.components.LocalKompaktViewportSpec
import com.epod.reader.ui.components.eInkClickable
import com.epod.reader.ui.components.eInkHorizontalSwipe
import com.epod.reader.ui.components.eInkVerticalSwipe
import com.epod.reader.ui.theme.EInkTheme
import com.epod.reader.ui.theme.EInkTypography
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun ReaderScreen(
    doc: ReaderDocumentEntity?,
    parsedDocument: ParsedDocument?,
    paginatedDocument: PaginatedDocument?,
    currentPage: Int,
    formatting: ReaderFormatting,
    footerMetricMode: com.epod.reader.engine.ReaderFooterMetricMode,
    readingCharsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
    nightMode: Boolean,
    animateGifs: Boolean = false,
    isScreenInteractive: Boolean = true,
    isDownloading: Boolean,
    isLoading: Boolean,
    loadError: String?,
    showOverlay: Boolean,
    showFormattingSheet: Boolean,
    confirmAction: ConfirmAction,
    onViewportMeasured: (
        widthPx: Int,
        heightPx: Int,
        density: Float,
        scaledDensity: Float,
        footerReservePx: Int,
    ) -> Unit,
    onPrevPage: () -> Unit,
    onNextPage: () -> Unit,
    onToggleOverlay: () -> Unit,
    onBack: () -> Unit,
    onOpenToc: () -> Unit,
    onToggleFormattingSheet: () -> Unit,
    onRequestConfirmAction: (ConfirmAction?) -> Unit,
    onConfirmPendingAction: () -> Unit,
    onCancelConfirmAction: () -> Unit,
    onSaveFeedToLater: () -> Unit = {},
    onMarkFeedUnseen: () -> Unit = {},
    onRetryLoad: () -> Unit,
    onSetFontFamily: (ReaderFontFamily) -> Unit,
    onSetFontSizeSp: (Int) -> Unit,
    onSetLineHeightMultiplier: (Float) -> Unit,
    onSetMarginPreset: (MarginPreset) -> Unit,
    onSetJustified: (Boolean) -> Unit,
    onSetNightMode: (Boolean) -> Unit,
    onSetAnimateGifs: (Boolean) -> Unit = {},
    onCycleFooterMetricMode: () -> Unit,
    peekInlineImageBitmap: (String) -> Bitmap?,
    loadInlineImageBitmap: suspend (String) -> Bitmap?,
    loadAnimatedMediaFile: suspend (String, String?) -> File? = { _, _ -> null },
    modifier: Modifier = Modifier,
    overlayTopInset: Dp = 0.dp,
) {
    val colors = EInkTheme.colors
    val density = LocalDensity.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var isLifecycleResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> isLifecycleResumed = true
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP,
                Lifecycle.Event.ON_DESTROY,
                -> isLifecycleResumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val shouldPlayAnimation = animateGifs && isLifecycleResumed && isScreenInteractive
    val currentPageData = paginatedDocument?.pages?.getOrNull(
        currentPage.coerceIn(0, (paginatedDocument.pageCount - 1).coerceAtLeast(0)),
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(colors.background),
        ) {
            val viewportWidthPx = constraints.maxWidth
            val viewportHeightPx = constraints.maxHeight
            val footerReservePx = with(density) { 56.dp.roundToPx() }

            LaunchedEffect(
                parsedDocument,
                viewportWidthPx,
                viewportHeightPx,
                formatting,
                density.density,
                density.fontScale,
            ) {
                if (parsedDocument != null && viewportWidthPx > 0 && viewportHeightPx > 0) {
                    onViewportMeasured(
                        viewportWidthPx,
                        viewportHeightPx,
                        density.density,
                        density.fontScale * density.density,
                        footerReservePx,
                    )
                }
            }

            when {
                isDownloading -> {
                    ReaderStatusBox(
                        title = doc?.title.orEmpty(),
                        message = "Downloading…",
                    )
                }

                loadError != null -> {
                    ReaderErrorBox(
                        message = loadError,
                        onRetry = onRetryLoad,
                        onBack = onBack,
                    )
                }

                isLoading || currentPageData == null -> {
                    ReaderStatusBox(
                        title = doc?.title.orEmpty(),
                        message = "Formatting pages…",
                    )
                }

                else -> {
                    val pageImagePaths = currentPageData.items
                        .filterIsInstance<PageSlice.ImageSlice>()
                        .mapNotNull { it.localPath }
                        .distinct()

                    val warmBitmaps = remember(pageImagePaths) {
                        buildMap {
                            for (path in pageImagePaths) {
                                peekInlineImageBitmap(path)?.let { bmp ->
                                    put(path, bmp.asImageBitmap())
                                }
                            }
                        }
                    }

                    val decodedImages by produceState<Map<String, ImageBitmap>>(
                        initialValue = warmBitmaps,
                        key1 = pageImagePaths,
                    ) {
                        if (pageImagePaths.isEmpty()) {
                            value = emptyMap()
                        } else {
                            val missingPaths = pageImagePaths.filterNot { it in warmBitmaps }
                            if (missingPaths.isEmpty()) {
                                value = warmBitmaps
                            } else {
                                val loadedMissing = withContext(Dispatchers.IO) {
                                    buildMap {
                                        for (path in missingPaths) {
                                            loadInlineImageBitmap(path)?.let { bmp ->
                                                put(path, bmp.asImageBitmap())
                                            }
                                        }
                                    }
                                }
                                value = warmBitmaps + loadedMissing
                            }
                        }
                    }

                    val pageAccessibilitySummary = remember(currentPageData) {
                        currentPageData.items
                            .mapNotNull { slice ->
                                when (slice) {
                                    is PageSlice.TextSlice -> slice.plainTextSlice.trim().takeIf { it.isNotEmpty() }
                                    is PageSlice.ImageSlice -> slice.alt?.trim()?.takeIf { it.isNotEmpty() }
                                    is PageSlice.RuleSlice -> null
                                }
                            }
                            .joinToString("\n")
                            .ifBlank { "Empty page" }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .eInkHorizontalSwipe(
                                threshold = 64.dp,
                                onSwipeLeft = onNextPage,
                                onSwipeRight = onPrevPage,
                            )
                            .eInkVerticalSwipe(
                                threshold = 56.dp,
                                onSwipeDown = onToggleOverlay,
                            )
                            .pointerInput(Unit) {
                                detectTapGestures { offset ->
                                    val third = size.width / 3f
                                    when {
                                        offset.x < third -> onPrevPage()
                                        offset.x > third * 2f -> onNextPage()
                                        else -> onToggleOverlay()
                                    }
                                }
                            },
                    ) {
                        val inkArgb = colors.ink.toArgb()
                        val badgeTextPaint = remember(inkArgb, density.density) {
                            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                color = inkArgb
                                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                                textSize = with(density) { 10.sp.toPx() }
                            }
                        }
                        val fallbackTextPaint = remember(inkArgb, density.density) {
                            TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                                color = inkArgb
                                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
                                textSize = with(density) { 12.sp.toPx() }
                            }
                        }
                        Canvas(
                            modifier = Modifier
                                .fillMaxSize()
                                .semantics { contentDescription = pageAccessibilitySummary },
                        ) {
                            val nativeCanvas = drawContext.canvas.nativeCanvas
                            for (slice in currentPageData.items) {
                                when (slice) {
                                    is PageSlice.TextSlice -> {
                                        AndroidStaticLayoutMeasurer.drawTextSlice(
                                            canvas = nativeCanvas,
                                            slice = slice,
                                            textColorArgb = inkArgb,
                                        )
                                    }

                                    is PageSlice.RuleSlice -> {
                                        val midY = slice.yPx + slice.heightPx * 0.5f
                                        drawLine(
                                            color = colors.ink,
                                            start = Offset(slice.xPx.toFloat(), midY),
                                            end = Offset((slice.xPx + slice.widthPx).toFloat(), midY),
                                            strokeWidth = slice.heightPx.toFloat().coerceAtLeast(1f),
                                        )
                                    }

                                    is PageSlice.ImageSlice -> {
                                        val img = slice.localPath?.let { decodedImages[it] }
                                        if (img != null) {
                                            drawImage(
                                                image = img,
                                                dstOffset = IntOffset(slice.xPx, slice.yPx),
                                                dstSize = IntSize(slice.widthPx, slice.heightPx),
                                            )
                                            if (slice.isAnimated && !animateGifs && slice.widthPx >= 64 && slice.heightPx >= 40) {
                                                val insetPx = 6.dp.toPx()
                                                val borderPx = 1.dp.toPx()
                                                val hPadPx = 5.dp.toPx()
                                                val vPadPx = 3.dp.toPx()
                                                val textWidth = badgeTextPaint.measureText("GIF")
                                                val fm = badgeTextPaint.fontMetrics
                                                val textHeight = fm.descent - fm.ascent
                                                val badgeW = (textWidth + hPadPx * 2f)
                                                    .coerceAtMost((slice.widthPx - insetPx * 2f).coerceAtLeast(1f))
                                                val badgeH = (textHeight + vPadPx * 2f)
                                                    .coerceAtMost((slice.heightPx - insetPx * 2f).coerceAtLeast(1f))
                                                val left = slice.xPx + slice.widthPx - insetPx - badgeW
                                                val top = slice.yPx + slice.heightPx - insetPx - badgeH
                                                drawRect(
                                                    color = colors.background,
                                                    topLeft = Offset(left, top),
                                                    size = Size(badgeW, badgeH),
                                                )
                                                drawRect(
                                                    color = colors.ink,
                                                    topLeft = Offset(left, top),
                                                    size = Size(badgeW, badgeH),
                                                    style = Stroke(width = borderPx),
                                                )
                                                val textX = left + (badgeW - textWidth) * 0.5f
                                                val textY = top + (badgeH - textHeight) * 0.5f - fm.ascent
                                                nativeCanvas.drawText("GIF", textX, textY, badgeTextPaint)
                                            }
                                        } else {
                                            val strokePx = 1.dp.toPx()
                                            val halfStroke = strokePx * 0.5f
                                            val rectW = (slice.widthPx.toFloat() - strokePx).coerceAtLeast(1f)
                                            val rectH = (slice.heightPx.toFloat() - strokePx).coerceAtLeast(1f)
                                            drawRect(
                                                color = colors.ink,
                                                topLeft = Offset(slice.xPx + halfStroke, slice.yPx + halfStroke),
                                                size = Size(rectW, rectH),
                                                style = Stroke(width = strokePx),
                                            )
                                            val label = slice.alt?.trim()?.takeIf { it.isNotEmpty() }
                                                ?: if (slice.isAnimated) "GIF unavailable offline" else "Image unavailable offline"
                                            val padPx = 8.dp.toPx().toInt()
                                            val availW = (slice.widthPx - padPx * 2).coerceAtLeast(0)
                                            val availH = (slice.heightPx - padPx * 2).coerceAtLeast(0)
                                            if (availW >= 16 && availH >= 14) {
                                                val lineHeight = (fallbackTextPaint.fontMetrics.descent - fallbackTextPaint.fontMetrics.ascent)
                                                    .coerceAtLeast(1f)
                                                val maxLines = (availH / lineHeight).toInt().coerceIn(1, 4)
                                                val layout = StaticLayout.Builder
                                                    .obtain(label, 0, label.length, fallbackTextPaint, availW)
                                                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                                                    .setMaxLines(maxLines)
                                                    .setEllipsize(TextUtils.TruncateAt.END)
                                                    .build()
                                                val textTop = slice.yPx + ((slice.heightPx - layout.height) * 0.5f)
                                                    .coerceAtLeast(padPx.toFloat())
                                                nativeCanvas.save()
                                                nativeCanvas.clipRect(
                                                    slice.xPx + padPx,
                                                    slice.yPx + padPx,
                                                    slice.xPx + slice.widthPx - padPx,
                                                    slice.yPx + slice.heightPx - padPx,
                                                )
                                                nativeCanvas.translate((slice.xPx + padPx).toFloat(), textTop)
                                                layout.draw(nativeCanvas)
                                                nativeCanvas.restore()
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (animateGifs) {
                            val animatedSlices = currentPageData.items
                                .filterIsInstance<PageSlice.ImageSlice>()
                                .filter { it.isAnimated }
                            for (slice in animatedSlices) {
                                key(slice.blockIndex, slice.src) {
                                    AnimatedGifSliceOverlay(
                                        slice = slice,
                                        shouldPlay = shouldPlayAnimation,
                                        loadAnimatedMediaFile = loadAnimatedMediaFile,
                                    )
                                }
                            }
                        }

                        if (currentPageData.isFinalPage && doc != null) {
                            FinalPageInlineActionBar(
                                doc = doc,
                                confirmAction = confirmAction,
                                onRequestConfirm = { onRequestConfirmAction(null) },
                                onConfirm = onConfirmPendingAction,
                                onCancel = onCancelConfirmAction,
                                onSaveFeedToLater = onSaveFeedToLater,
                                onMarkFeedUnseen = onMarkFeedUnseen,
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .height(52.dp)
                                    .padding(horizontal = 16.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }

            if (showOverlay) {
                val effectiveOverlayTopInset =
                    if (LocalKompaktViewportSpec.current?.isActive == true) 0.dp else overlayTopInset
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .background(colors.background)
                        .pointerInput(Unit) {
                            detectTapGestures { /* Consume overlay taps */ }
                        },
                ) {
                    if (effectiveOverlayTopInset > 0.dp) {
                        Spacer(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(effectiveOverlayTopInset),
                        )
                    }
                    ReaderTopOverlayBar(
                        doc = doc,
                        hasToc = doc?.isBook == true && !parsedDocument?.toc.isNullOrEmpty(),
                        showFormattingSheet = showFormattingSheet,
                        confirmAction = confirmAction,
                        onBack = onBack,
                        onOpenToc = onOpenToc,
                        onToggleFormatting = onToggleFormattingSheet,
                        onRequestConfirm = { onRequestConfirmAction(null) },
                        onConfirm = onConfirmPendingAction,
                        onCancel = onCancelConfirmAction,
                        onSaveFeedToLater = onSaveFeedToLater,
                        onMarkFeedUnseen = onMarkFeedUnseen,
                    )

                    if (showFormattingSheet) {
                        FormattingSheet(
                            formatting = formatting,
                            nightMode = nightMode,
                            animateGifs = animateGifs,
                            onSetFontFamily = onSetFontFamily,
                            onSetFontSizeSp = onSetFontSizeSp,
                            onSetLineHeightMultiplier = onSetLineHeightMultiplier,
                            onSetMarginPreset = onSetMarginPreset,
                            onSetJustified = onSetJustified,
                            onSetNightMode = onSetNightMode,
                            onSetAnimateGifs = onSetAnimateGifs,
                        )
                    }
                }
            }
        }

        EInkDivider(thickness = 1.dp)
        ReaderBottomStatusStrip(
            doc = doc,
            paginatedDocument = paginatedDocument,
            currentPage = currentPage,
            footerMetricMode = footerMetricMode,
            readingCharsPerMinute = readingCharsPerMinute,
            onCycleMode = onCycleFooterMetricMode,
        )
    }
}

@Composable
private fun ReaderStatusBox(
    title: String,
    message: String,
) {
    val colors = EInkTheme.colors
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (title.isNotBlank()) {
            BasicText(
                text = title,
                style = EInkTypography.rowTitle.copy(
                    color = colors.ink,
                    textAlign = TextAlign.Center,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(10.dp))
        }
        BasicText(
            text = message,
            style = EInkTypography.body.copy(
                color = colors.ink,
                textAlign = TextAlign.Center,
            ),
        )
    }
}

@Composable
private fun ReaderErrorBox(
    message: String,
    onRetry: () -> Unit,
    onBack: () -> Unit,
) {
    val colors = EInkTheme.colors
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BasicText(
            text = message,
            style = EInkTypography.body.copy(
                color = colors.ink,
                textAlign = TextAlign.Center,
            ),
        )
        Spacer(modifier = Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            EInkButton(
                text = "Retry",
                onClick = onRetry,
                filled = true,
                minHeight = 42.dp,
                modifier = Modifier.defaultMinSize(minWidth = 96.dp),
            )
            EInkButton(
                text = "Back",
                onClick = onBack,
                filled = false,
                minHeight = 42.dp,
                modifier = Modifier.defaultMinSize(minWidth = 96.dp),
            )
        }
    }
}

@Composable
private fun FinalPageInlineActionBar(
    doc: ReaderDocumentEntity,
    confirmAction: ConfirmAction,
    onRequestConfirm: () -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onSaveFeedToLater: () -> Unit,
    onMarkFeedUnseen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val buttonLabel = when {
        doc.isBook -> "Mark Book Finished"
        doc.isArchived -> "Move to Later"
        else -> "Archive Article"
    }
    val promptLabel = confirmPromptLabel(doc, confirmAction)

    Box(
        modifier = modifier.background(colors.background),
        contentAlignment = Alignment.Center,
    ) {
        if (doc.isFeed) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                EInkButton(
                    text = "Save to Later",
                    onClick = onSaveFeedToLater,
                    filled = true,
                    minHeight = 40.dp,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f),
                )
                EInkButton(
                    text = "Mark Unseen",
                    onClick = onMarkFeedUnseen,
                    filled = false,
                    minHeight = 40.dp,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f),
                )
            }
        } else if (confirmAction == ConfirmAction.NONE) {
            EInkButton(
                text = buttonLabel,
                onClick = onRequestConfirm,
                filled = false,
                minHeight = 40.dp,
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 6.dp),
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            ) {
                BasicText(
                    text = promptLabel,
                    style = EInkTypography.button.copy(color = colors.ink),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                EInkButton(
                    text = "Yes",
                    onClick = onConfirm,
                    filled = true,
                    minHeight = 38.dp,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                    modifier = Modifier.defaultMinSize(minWidth = 60.dp),
                )
                EInkButton(
                    text = "No",
                    onClick = onCancel,
                    filled = false,
                    minHeight = 38.dp,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                    modifier = Modifier.defaultMinSize(minWidth = 60.dp),
                )
            }
        }
    }
}

@Composable
private fun ReaderTopOverlayBar(
    doc: ReaderDocumentEntity?,
    hasToc: Boolean,
    showFormattingSheet: Boolean,
    confirmAction: ConfirmAction,
    onBack: () -> Unit,
    onOpenToc: () -> Unit,
    onToggleFormatting: () -> Unit,
    onRequestConfirm: () -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onSaveFeedToLater: () -> Unit,
    onMarkFeedUnseen: () -> Unit,
) {
    val colors = EInkTheme.colors
    val compactLabelStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold)
    val isFeedDoc = doc?.isFeed == true

    if (!isFeedDoc && confirmAction != ConfirmAction.NONE && doc != null) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 46.dp)
                .background(colors.background)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BasicText(
                text = confirmPromptLabel(doc, confirmAction),
                style = EInkTypography.headerTitle.copy(color = colors.ink),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 2.dp),
            )
            EInkButton(
                text = "Yes",
                onClick = onConfirm,
                filled = true,
                minHeight = 32.dp,
                borderWidth = 2.dp,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                textStyle = compactLabelStyle,
                modifier = Modifier.defaultMinSize(minWidth = 56.dp),
            )
            EInkButton(
                text = "No",
                onClick = onCancel,
                filled = false,
                minHeight = 32.dp,
                borderWidth = 2.dp,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                textStyle = compactLabelStyle,
                modifier = Modifier.defaultMinSize(minWidth = 56.dp),
            )
        }
        EInkDivider(thickness = 2.dp)
    } else {
        val compactHorizPad = if (isFeedDoc) 8.dp else 10.dp
        EInkTopBar(
            leftContent = {
                EInkBackButton(
                    label = "Back",
                    onClick = onBack,
                    textStyle = EInkTypography.headerTitle,
                )
            },
            rightContent = {
                if (hasToc) {
                    EInkButton(
                        text = "TOC",
                        onClick = onOpenToc,
                        minHeight = 32.dp,
                        borderWidth = 2.dp,
                        contentPadding = PaddingValues(horizontal = compactHorizPad, vertical = 4.dp),
                        textStyle = compactLabelStyle,
                    )
                }
                EInkButton(
                    text = "Aa",
                    contentDescription = "Formatting options",
                    onClick = onToggleFormatting,
                    filled = showFormattingSheet,
                    minHeight = 32.dp,
                    borderWidth = 2.dp,
                    contentPadding = PaddingValues(horizontal = compactHorizPad, vertical = 4.dp),
                    textStyle = compactLabelStyle,
                )
                if (isFeedDoc) {
                    EInkButton(
                        text = "Later",
                        contentDescription = "Save to Later",
                        onClick = onSaveFeedToLater,
                        minHeight = 32.dp,
                        borderWidth = 2.dp,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        textStyle = compactLabelStyle,
                    )
                    EInkButton(
                        text = "Unseen",
                        contentDescription = "Mark Unseen",
                        onClick = onMarkFeedUnseen,
                        minHeight = 32.dp,
                        borderWidth = 2.dp,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        textStyle = compactLabelStyle,
                    )
                } else {
                    EInkIconButton(
                        contentDescription = when {
                            doc?.isBook == true -> "Mark book finished"
                            doc?.isArchived == true -> "Move article to Later"
                            else -> "Archive article"
                        },
                        onClick = onRequestConfirm,
                        enabled = doc != null,
                        buttonSize = 32.dp,
                        modifier = Modifier.size(32.dp),
                    ) { fgColor ->
                        CheckmarkGlyph(
                            color = fgColor,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            },
        )
    }
}

@Composable
private fun ReaderBottomStatusStrip(
    doc: ReaderDocumentEntity?,
    paginatedDocument: PaginatedDocument?,
    currentPage: Int,
    footerMetricMode: com.epod.reader.engine.ReaderFooterMetricMode,
    readingCharsPerMinute: Float,
    onCycleMode: () -> Unit,
) {
    val colors = EInkTheme.colors
    val totalPages = paginatedDocument?.pageCount?.coerceAtLeast(1) ?: 1
    val safeIndex = currentPage.coerceIn(0, totalPages - 1)
    val pageData = paginatedDocument?.pages?.getOrNull(safeIndex)
    val leftLabel = pageData?.activeChapterTitle
        ?: doc?.sourceName?.ifBlank { doc.author }?.ifBlank { doc.title }
        ?: ""
    val rightLabel = if (paginatedDocument != null) {
        EInkFormatters.formatReaderFooterRightLabel(
            doc = doc,
            paginated = paginatedDocument,
            pageIndex = safeIndex,
            mode = footerMetricMode,
            charsPerMinute = readingCharsPerMinute,
        )
    } else {
        "—"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(28.dp)
            .background(colors.background)
            .eInkClickable(
                contentDescription = "Reading progress: $rightLabel. Tap to cycle page and time metrics.",
                onClick = onCycleMode,
            )
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BasicText(
            text = leftLabel,
            style = EInkTypography.caption.copy(
                color = colors.ink,
                fontSize = 11.sp,
                lineHeight = 14.sp,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        BasicText(
            text = rightLabel,
            style = EInkTypography.caption.copy(
                color = colors.ink,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun AnimatedGifSliceOverlay(
    slice: PageSlice.ImageSlice,
    shouldPlay: Boolean,
    loadAnimatedMediaFile: suspend (String, String?) -> File?,
) {
    val density = LocalDensity.current
    val drawable by produceState<AnimatedImageDrawable?>(
        initialValue = null,
        slice.src,
        slice.localPath,
        slice.widthPx,
        slice.heightPx,
    ) {
        value = withContext(Dispatchers.IO) {
            val file = loadAnimatedMediaFile(slice.src, slice.localPath) ?: return@withContext null
            runCatching {
                val source = ImageDecoder.createSource(file)
                val decoded = ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                    val targetW = slice.widthPx.coerceAtLeast(1)
                    val targetH = slice.heightPx.coerceAtLeast(1)
                    if (info.size.width > targetW * 2 || info.size.height > targetH * 2) {
                        decoder.setTargetSize(targetW, targetH)
                    }
                }
                (decoded as? AnimatedImageDrawable)?.apply {
                    repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                }
            }.getOrNull()
        }
    }

    DisposableEffect(drawable) {
        onDispose {
            drawable?.stop()
        }
    }

    DisposableEffect(drawable, shouldPlay) {
        val current = drawable
        if (current != null) {
            if (shouldPlay) {
                current.start()
            } else {
                current.stop()
            }
        }
        onDispose {
            current?.stop()
        }
    }

    val activeDrawable = drawable
    if (activeDrawable != null) {
        AndroidView(
            factory = { ctx ->
                ImageView(ctx).apply {
                    isClickable = false
                    isLongClickable = false
                    isFocusable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    scaleType = ImageView.ScaleType.FIT_XY
                    setImageDrawable(activeDrawable)
                }
            },
            update = { view ->
                if (view.drawable !== activeDrawable) {
                    view.setImageDrawable(activeDrawable)
                }
                if (shouldPlay) {
                    activeDrawable.start()
                } else {
                    activeDrawable.stop()
                }
            },
            modifier = Modifier
                .offset { IntOffset(slice.xPx, slice.yPx) }
                .size(
                    width = with(density) { slice.widthPx.toDp() },
                    height = with(density) { slice.heightPx.toDp() },
                ),
        )
    }
}

private fun confirmPromptLabel(
    doc: ReaderDocumentEntity,
    action: ConfirmAction,
): String = when (action) {
    ConfirmAction.ARCHIVE_ARTICLE -> "Archive?"
    ConfirmAction.MOVE_TO_LATER -> "Move to Later?"
    ConfirmAction.FINISH_BOOK -> "Mark Finished?"
    ConfirmAction.NONE -> when {
        doc.isBook -> "Mark Finished?"
        doc.isArchived -> "Move to Later?"
        else -> "Archive?"
    }
}
