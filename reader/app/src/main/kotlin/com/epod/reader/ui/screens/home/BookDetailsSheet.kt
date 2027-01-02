package com.epod.reader.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkSheetHandle
import com.epod.eink.ui.components.rememberResponsiveUiSpacing
import com.epod.eink.ui.components.shouldStackSettingRow
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.db.XRayBookStateEntity
import com.epod.reader.engine.xray.XRayBookIndexStatus
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.HeartGlyph

@Composable
internal fun BookDetailsSheet(
    book: ReaderDocumentEntity,
    isDownloading: Boolean,
    onSetStatus: (String, BookStatus) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onOpenBook: (ReaderDocumentEntity) -> Unit,
    onDownloadBook: (String) -> Unit,
    onRemoveDownload: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    hostedInSheet: Boolean = false,
    seriesBookCount: Int = 0,
    onOpenSeries: (() -> Unit)? = null,
    xrayBookState: XRayBookStateEntity? = null,
    xrayHasApiKey: Boolean = false,
    showXRayCellularConfirm: Boolean = false,
    onPrepareOrResumeXRay: ((String) -> Unit)? = null,
    onIndexFullBookXRay: ((String) -> Unit)? = null,
    onPauseXRay: ((String) -> Unit)? = null,
    onConfirmXRayCellular: ((String, Boolean) -> Unit)? = null,
    onDismissXRayCellularConfirm: (() -> Unit)? = null,
    onOpenXRayConfig: (() -> Unit)? = null,
    xrayCellularConfirmIsFullBook: Boolean = false,
    isOnline: Boolean = true,
    isUnmeteredWifi: Boolean = true,
    onIndexNowOnMetered: ((String) -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val uiSpacing = rememberResponsiveUiSpacing()
    if (!hostedInSheet) {
        BackHandler(enabled = true, onBack = onDismiss)
    }

    val seriesIdx = EInkFormatters.formatSeriesIndexLabel(book.seriesIndex)
    val seriesSegment = book.seriesName.trim()
        .takeIf { it.isNotEmpty() }
        ?.let { name -> if (seriesIdx.isNotEmpty()) "$name $seriesIdx" else name }
    val primaryMeta = listOfNotNull(
        book.author.trim().takeIf { it.isNotEmpty() },
        seriesSegment,
    ).joinToString(" · ")

    val pct = EInkFormatters.formatProgressPercent(book.bookListProgress)
    val statusSegment = when (book.resolvedBookStatus) {
        BookStatus.FINISHED -> "Finished"
        BookStatus.DID_NOT_FINISH -> "DNF · $pct%"
        BookStatus.READING -> "$pct% read"
        BookStatus.WANT_TO_READ -> if (book.bookListProgress > 0f) "WTR · $pct%" else "0% read"
    }
    val downloadSegment = when {
        isDownloading -> "Downloading…"
        book.isDownloaded -> "Downloaded"
        else -> "Cloud"
    }
    val secondaryMeta = listOfNotNull(
        book.pageCount.takeIf { it > 0 }?.let { "$it pages" },
        statusSegment,
        downloadSegment,
    ).joinToString(" · ")

    val currentStatus = book.resolvedBookStatus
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
    val sheetColumn: @Composable (Modifier) -> Unit = { colMod ->
        Column(
            modifier = colMod
                .widthIn(max = if (uiSpacing.isExpanded) 720.dp else 680.dp)
                .fillMaxWidth()
                .then(sheetShadowModifier)
                .background(sheetBg, sheetShape)
                .pointerInput(Unit) {
                    detectTapGestures { /* Consume taps inside sheet */ }
                },
        ) {
            if (style.isTonal) {
                EInkSheetHandle()
            } else {
                EInkDivider(thickness = style.barDividerWidth)
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        horizontal = uiSpacing.sheetHorizontalPaddingDp,
                        vertical = uiSpacing.sheetVerticalPaddingDp,
                    ),
                verticalArrangement = Arrangement.spacedBy(uiSpacing.buttonSpacingDp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(uiSpacing.buttonSpacingDp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        BasicText(
                            text = book.title.ifBlank { "Untitled Book" },
                            style = EInkTypography.heading.copy(color = colors.ink),
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (primaryMeta.isNotEmpty()) {
                            BasicText(
                                text = primaryMeta,
                                style = EInkTypography.caption.copy(
                                    color = colors.inkSecondary,
                                    fontFeatureSettings = "tnum",
                                ),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicText(
                            text = secondaryMeta,
                            style = EInkTypography.caption.copy(
                                color = colors.inkSecondary,
                                fontWeight = FontWeight.Normal,
                                fontFeatureSettings = "tnum",
                            ),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    EInkIconButton(
                        contentDescription = if (book.isFavorite) "Remove from favorites" else "Add to favorites",
                        onClick = { onToggleFavorite(book.id) },
                        buttonSize = 36.dp,
                        modifier = Modifier.size(36.dp),
                    ) { fgColor ->
                        HeartGlyph(
                            filled = book.isFavorite,
                            color = if (book.isFavorite) colors.accent else fgColor,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }

                EInkDivider(thickness = 1.dp)

                BasicText(
                    text = "STATUS",
                    style = EInkTypography.caption.copy(
                        color = colors.inkSecondary,
                        fontWeight = FontWeight.Bold,
                    ),
                    maxLines = 1,
                )

                val statusRows = listOf(
                    BookStatus.WANT_TO_READ to BookStatus.READING,
                    BookStatus.FINISHED to BookStatus.DID_NOT_FINISH,
                )
                val fontScale = LocalDensity.current.fontScale
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val stackRows = shouldStackSettingRow(
                        availableWidthDp = maxWidth.value,
                        fontScale = fontScale,
                    ) || fontScale >= 1.35f
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(uiSpacing.buttonSpacingDp),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(if (uiSpacing.isExpanded) 10.dp else 6.dp),
                        ) {
                            for ((leftStatus, rightStatus) in statusRows) {
                                BookDetailsButtonPair(
                                    stacked = stackRows,
                                    first = { buttonModifier ->
                                        BookStatusChoiceButton(
                                            status = leftStatus,
                                            selected = currentStatus == leftStatus,
                                            onClick = { onSetStatus(book.id, leftStatus) },
                                            modifier = buttonModifier,
                                        )
                                    },
                                    second = { buttonModifier ->
                                        BookStatusChoiceButton(
                                            status = rightStatus,
                                            selected = currentStatus == rightStatus,
                                            onClick = { onSetStatus(book.id, rightStatus) },
                                            modifier = buttonModifier,
                                        )
                                    },
                                )
                            }
                        }

                        EInkDivider(thickness = 1.dp)

                        val downloadActionLabel = when {
                            isDownloading -> "Downloading…"
                            book.isDownloaded -> "Remove Download"
                            else -> "Download"
                        }
                        BookDetailsButtonPair(
                            stacked = stackRows,
                            first = { buttonModifier ->
                                EInkButton(
                                    text = "Open Book",
                                    onClick = { onOpenBook(book) },
                                    filled = true,
                                    minHeight = 42.dp,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                    modifier = buttonModifier,
                                )
                            },
                            second = { buttonModifier ->
                                EInkButton(
                                    text = downloadActionLabel,
                                    onClick = {
                                        if (book.isDownloaded) {
                                            onRemoveDownload(book.id)
                                        } else {
                                            onDownloadBook(book.id)
                                        }
                                    },
                                    filled = false,
                                    enabled = !isDownloading,
                                    tone = if (book.isDownloaded) EInkButtonTone.DESTRUCTIVE else EInkButtonTone.PRIMARY,
                                    minHeight = 42.dp,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                    modifier = buttonModifier,
                                )
                            },
                        )
                        if (onOpenSeries != null && seriesBookCount >= 2) {
                            EInkButton(
                                text = "View Series ($seriesBookCount)",
                                onClick = onOpenSeries,
                                filled = false,
                                minHeight = 40.dp,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                textStyle = EInkTypography.caption.copy(
                                    fontWeight = FontWeight.Bold,
                                    fontFeatureSettings = "tnum",
                                ),
                                contentDescription = if (book.seriesName.isNotBlank()) {
                                    "View series ${book.seriesName.trim()}, $seriesBookCount books"
                                } else {
                                    "View series, $seriesBookCount books"
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        if (onPrepareOrResumeXRay != null || onOpenXRayConfig != null) {
                            EInkDivider(thickness = 1.dp)
                            val xrayStatus = xrayBookState?.resolvedStatus ?: XRayBookIndexStatus.NOT_INDEXED
                            val completedBlocks = xrayBookState?.completedBlocks ?: 0
                            val totalBlocks = xrayBookState?.totalBlocks ?: 0
                            val targetBlocks = xrayBookState?.targetBlocks
                            val isPartialReady = xrayStatus == XRayBookIndexStatus.READY &&
                                totalBlocks > 0 &&
                                completedBlocks < totalBlocks
                            val isActiveRolling = xrayStatus.isActiveOrPending &&
                                targetBlocks != null &&
                                totalBlocks > 0 &&
                                targetBlocks < totalBlocks
                            val isWaitingForNetwork = xrayStatus.isActiveOrPending && !isOnline
                            val isWaitingForUnmeteredWifi = xrayStatus.isActiveOrPending &&
                                isOnline &&
                                !isUnmeteredWifi &&
                                xrayBookState?.requestedOnCellular == false
                            val xrayStatusText = when (xrayStatus) {
                                XRayBookIndexStatus.NOT_INDEXED -> if (xrayHasApiKey) "Not indexed" else "Set API key"
                                XRayBookIndexStatus.QUEUED,
                                XRayBookIndexStatus.INDEXING,
                                -> if (isWaitingForNetwork) {
                                    if (totalBlocks > 0) {
                                        "Offline \u00B7 $completedBlocks/${targetBlocks ?: totalBlocks}"
                                    } else {
                                        "Offline \u00B7 queued"
                                    }
                                } else if (isWaitingForUnmeteredWifi) {
                                    if (totalBlocks > 0) {
                                        "Waiting for Wi-Fi ($completedBlocks/${targetBlocks ?: totalBlocks})"
                                    } else {
                                        "Waiting for Wi-Fi"
                                    }
                                } else if (isActiveRolling) {
                                    "Indexing $completedBlocks/$targetBlocks (of $totalBlocks)"
                                } else if (totalBlocks > 0) {
                                    "Indexing $completedBlocks/$totalBlocks"
                                } else {
                                    "Indexing…"
                                }
                                XRayBookIndexStatus.PAUSED -> if (totalBlocks > 0) {
                                    "Paused $completedBlocks/$totalBlocks"
                                } else {
                                    "Paused"
                                }
                                XRayBookIndexStatus.READY -> if (isPartialReady) {
                                    "Indexed $completedBlocks/$totalBlocks"
                                } else {
                                    "Ready"
                                }
                                XRayBookIndexStatus.FAILED -> "Failed"
                                XRayBookIndexStatus.STALE -> "Book updated"
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(1.dp),
                                ) {
                                    BasicText(
                                        text = "Offline X-Ray",
                                        style = EInkTypography.caption.copy(
                                            color = colors.ink,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    BasicText(
                                        text = xrayStatusText,
                                        style = EInkTypography.caption.copy(
                                            color = if (xrayStatus == XRayBookIndexStatus.FAILED) colors.danger else colors.inkSecondary,
                                            fontFeatureSettings = "tnum",
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                when (xrayStatus) {
                                    XRayBookIndexStatus.QUEUED,
                                    XRayBookIndexStatus.INDEXING,
                                    -> if (onPauseXRay != null) {
                                        EInkButton(
                                            text = "Pause",
                                            onClick = { onPauseXRay(book.id) },
                                            filled = false,
                                            minHeight = 40.dp,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                        )
                                    }
                                    XRayBookIndexStatus.READY -> {
                                        if (isPartialReady && onIndexFullBookXRay != null && !stackRows) {
                                            EInkButton(
                                                text = "Index Full Book",
                                                onClick = { onIndexFullBookXRay(book.id) },
                                                filled = false,
                                                minHeight = 40.dp,
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                            )
                                        } else {
                                            BasicText(
                                                text = if (isPartialReady) "Partial" else "Indexed",
                                                style = EInkTypography.caption.copy(
                                                    color = colors.ink,
                                                    fontWeight = FontWeight.Bold,
                                                ),
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                    XRayBookIndexStatus.NOT_INDEXED,
                                    XRayBookIndexStatus.PAUSED,
                                    XRayBookIndexStatus.FAILED,
                                    XRayBookIndexStatus.STALE,
                                    -> {
                                        if (!xrayHasApiKey && onOpenXRayConfig != null) {
                                            EInkButton(
                                                text = "Setup",
                                                onClick = onOpenXRayConfig,
                                                filled = false,
                                                minHeight = 40.dp,
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                            )
                                        } else if (onPrepareOrResumeXRay != null) {
                                            val btnLabel = when (xrayStatus) {
                                                XRayBookIndexStatus.PAUSED -> "Resume"
                                                XRayBookIndexStatus.STALE -> "Re-index"
                                                XRayBookIndexStatus.FAILED -> "Retry"
                                                else -> "Prepare"
                                            }
                                            EInkButton(
                                                text = btnLabel,
                                                onClick = { onPrepareOrResumeXRay(book.id) },
                                                filled = false,
                                                minHeight = 40.dp,
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                            )
                                        }
                                    }
                                }
                            }
                            if (isWaitingForUnmeteredWifi && onIndexNowOnMetered != null) {
                                EInkButton(
                                    text = "Index Now",
                                    onClick = { onIndexNowOnMetered(book.id) },
                                    filled = true,
                                    minHeight = 36.dp,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            if ((isPartialReady && stackRows) || isActiveRolling) {
                                onIndexFullBookXRay?.let { indexFull ->
                                    EInkButton(
                                        text = "Index Full Book",
                                        onClick = { indexFull(book.id) },
                                        filled = false,
                                        minHeight = 36.dp,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (hostedInSheet) {
        sheetColumn(modifier)
    } else {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(colors.scrim)
                .pointerInput(Unit) {
                    detectTapGestures { onDismiss() }
                },
            contentAlignment = Alignment.BottomCenter,
        ) {
            sheetColumn(Modifier)
            if (showXRayCellularConfirm && onConfirmXRayCellular != null && onDismissXRayCellularConfirm != null) {
                XRayCellularConfirmDialog(
                    onUseCellular = { onConfirmXRayCellular(book.id, true) },
                    onQueueWifiOnly = { onConfirmXRayCellular(book.id, false) },
                    onCancel = onDismissXRayCellularConfirm,
                    isFullBook = xrayCellularConfirmIsFullBook,
                )
            }
        }
    }
}

@Composable
private fun BookDetailsButtonPair(
    stacked: Boolean,
    first: @Composable (Modifier) -> Unit,
    second: @Composable (Modifier) -> Unit,
) {
    val uiSpacing = rememberResponsiveUiSpacing()
    if (stacked) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(if (uiSpacing.isExpanded) 10.dp else 6.dp),
        ) {
            first(Modifier.fillMaxWidth())
            second(Modifier.fillMaxWidth())
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(uiSpacing.buttonSpacingDp),
        ) {
            first(Modifier.weight(1f))
            second(Modifier.weight(1f))
        }
    }
}

@Composable
private fun BookStatusChoiceButton(
    status: BookStatus,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    EInkButton(
        text = status.label,
        onClick = onClick,
        filled = selected,
        minHeight = 40.dp,
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
        contentDescription = "${status.label}${if (selected) ", selected" else ""}",
        modifier = modifier,
    )
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun BookDetailsSheetKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            BookDetailsSheet(
                book = ReaderDocumentEntity(
                    id = "preview_book",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "currently_reading",
                    title = "Leviathan Wakes",
                    author = "James S. A. Corey",
                    seriesName = "The Expanse",
                    seriesIndex = 1f,
                    pageCount = 560,
                    readingProgress = 0.42f,
                    isDownloaded = true,
                    isFavorite = true,
                ),
                isDownloading = false,
                onSetStatus = { _, _ -> },
                onToggleFavorite = {},
                onOpenBook = {},
                onDownloadBook = {},
                onRemoveDownload = {},
                onDismiss = {},
                seriesBookCount = 9,
                onOpenSeries = {},
            )
        }
    }
}
