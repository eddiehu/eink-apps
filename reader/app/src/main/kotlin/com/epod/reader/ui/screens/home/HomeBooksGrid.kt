package com.epod.reader.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkCombinedClickable
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.BookLibraryItem
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.ui.components.BookCoverFallback
import com.epod.reader.ui.components.CloudDownloadGlyph
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.HeartGlyph
import com.epod.reader.ui.components.SeriesStackGlyph

@Composable
internal fun BooksTwoByTwoGridPage(
    items: List<BookLibraryItem>,
    nonEInkMode: Boolean,
    activeDownloads: Set<String>,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
    onOpenSeriesStack: (String) -> Unit,
    onOpenBookDetails: (String) -> Unit,
    peekCachedCover: (String) -> Bitmap?,
    loadCoverBitmap: suspend (ReaderDocumentEntity) -> Bitmap?,
    continueReadingBookId: String? = null,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useSingleRow = shouldUseCompactLandscapeBookRow(
            maxWidthDp = maxWidth.value,
            maxHeightDp = maxHeight.value,
        )
        if (useSingleRow) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (colIdx in 0 until 4) {
                    val item = items.getOrNull(colIdx)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    ) {
                        if (item != null) {
                            key(item.stableKey, nonEInkMode) {
                                BookGridItemCell(
                                    item = item,
                                    nonEInkMode = nonEInkMode,
                                    activeDownloads = activeDownloads,
                                    continueReadingBookId = continueReadingBookId,
                                    onOpenDocument = onOpenDocument,
                                    onOpenSeriesStack = onOpenSeriesStack,
                                    onOpenBookDetails = onOpenBookDetails,
                                    peekCachedCover = peekCachedCover,
                                    loadCoverBitmap = loadCoverBitmap,
                                )
                            }
                        }
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (rowIdx in 0 until 2) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        for (colIdx in 0 until 2) {
                            val item = items.getOrNull(rowIdx * 2 + colIdx)
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                            ) {
                                if (item != null) {
                                    key(item.stableKey, nonEInkMode) {
                                        BookGridItemCell(
                                            item = item,
                                            nonEInkMode = nonEInkMode,
                                            activeDownloads = activeDownloads,
                                            continueReadingBookId = continueReadingBookId,
                                            onOpenDocument = onOpenDocument,
                                            onOpenSeriesStack = onOpenSeriesStack,
                                            onOpenBookDetails = onOpenBookDetails,
                                            peekCachedCover = peekCachedCover,
                                            loadCoverBitmap = loadCoverBitmap,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun BookGridItemCell(
    item: BookLibraryItem,
    nonEInkMode: Boolean,
    activeDownloads: Set<String>,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
    onOpenSeriesStack: (String) -> Unit,
    onOpenBookDetails: (String) -> Unit,
    peekCachedCover: (String) -> Bitmap?,
    loadCoverBitmap: suspend (ReaderDocumentEntity) -> Bitmap?,
    scrollable: Boolean = false,
    continueReadingBookId: String? = null,
) {
    when (item) {
        is BookLibraryItem.SingleBook -> {
            BookGridCell(
                book = item.book,
                nonEInkMode = nonEInkMode,
                isDownloading = item.book.id in activeDownloads,
                isContinueReading = item.book.id == continueReadingBookId,
                seriesTotalCount = item.seriesTotalCount,
                onOpenSeries = if (
                    item.book.id == continueReadingBookId &&
                    item.seriesKey.isNotEmpty() &&
                    item.seriesTotalCount >= 2
                ) {
                    { onOpenSeriesStack(item.seriesKey) }
                } else {
                    null
                },
                onClick = { onOpenDocument(item.book) },
                onLongClick = { onOpenBookDetails(item.book.id) },
                peekCachedCover = peekCachedCover,
                loadCoverBitmap = loadCoverBitmap,
                scrollable = scrollable,
            )
        }

        is BookLibraryItem.SeriesStack -> {
            SeriesStackGridCell(
                stack = item,
                nonEInkMode = nonEInkMode,
                onClick = { onOpenSeriesStack(item.seriesKey) },
                peekCachedCover = peekCachedCover,
                loadCoverBitmap = loadCoverBitmap,
                scrollable = scrollable,
            )
        }
    }
}

@Composable
internal fun BookGridCell(
    book: ReaderDocumentEntity,
    nonEInkMode: Boolean,
    isDownloading: Boolean,
    onClick: () -> Unit,
    peekCachedCover: (String) -> Bitmap?,
    loadCoverBitmap: suspend (ReaderDocumentEntity) -> Bitmap?,
    scrollable: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    isContinueReading: Boolean = false,
    seriesTotalCount: Int = 0,
    onOpenSeries: (() -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val coverBorderWidth = if (isContinueReading) {
        (style.controlBorderWidth + 0.5.dp).coerceAtLeast(2.dp)
    } else {
        style.subtleBorderWidth
    }
    val coverBorderColor = if (isContinueReading) colors.accent else colors.border
    val coverBitmap by produceState<Bitmap?>(
        initialValue = peekCachedCover(book.id),
        key1 = book.id,
        key2 = book.localCoverPath,
        key3 = nonEInkMode,
    ) {
        value = peekCachedCover(book.id) ?: loadCoverBitmap(book)
    }
    val seriesIndexBadge = EInkFormatters.formatSeriesIndexLabel(book.seriesIndex)

    Column(
        modifier = Modifier
            .then(if (scrollable) Modifier.fillMaxWidth() else Modifier.fillMaxSize())
            .eInkCombinedClickable(
                contentDescription = if (isContinueReading) {
                    EInkFormatters.formatContinueReadingContentDescription(book, isDownloading)
                } else {
                    book.title.ifBlank { "Untitled Book" }
                },
                onLongClick = onLongClick,
                onClick = onClick,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val loadedCoverBg = resolveCoverSurfaceColor(colors, style)
        Box(
            modifier = Modifier
                .then(
                    if (scrollable) {
                        Modifier
                            .fillMaxWidth()
                            .aspectRatio(2f / 3f)
                    } else {
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .aspectRatio(2f / 3f, matchHeightConstraintsFirst = !scrollable)
                    .then(if (scrollable) Modifier.fillMaxSize() else Modifier)
                    .border(width = coverBorderWidth, color = coverBorderColor)
                    // Never invert covers in Night Mode; keep paper-white backing on E-Ink and surfaceSubtle in tonal mode
                    .background(if (coverBitmap != null) loadedCoverBg else colors.surface),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = coverBitmap
                if (bmp != null) {
                    val imageBmp = remember(bmp) { bmp.asImageBitmap() }
                    Image(
                        bitmap = imageBmp,
                        contentDescription = book.title,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    BookCoverFallback(
                        title = book.title,
                        author = book.author,
                    )
                }
                if (isContinueReading && seriesTotalCount >= 2 && onOpenSeries != null) {
                    val badgeLabel = EInkFormatters.formatContinueSeriesBadgeLabel(
                        seriesIndex = book.seriesIndex,
                        seriesTotalCount = seriesTotalCount,
                    )
                    val seriesName = book.seriesName.trim().ifEmpty { "books" }
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .defaultMinSize(minWidth = 36.dp, minHeight = 36.dp)
                            .eInkClickable(
                                contentDescription = "View series $seriesName, $seriesTotalCount books",
                                onClick = onOpenSeries,
                            )
                            .padding(4.dp),
                        contentAlignment = Alignment.TopStart,
                    ) {
                        BookCountBadge(
                            text = badgeLabel,
                            eInkContrastBorder = true,
                            leadingIcon = { badgeFg ->
                                SeriesStackGlyph(
                                    color = badgeFg,
                                    modifier = Modifier.size(10.dp),
                                )
                            },
                        )
                    }
                } else if (seriesIndexBadge.isNotEmpty()) {
                    BookCountBadge(
                        text = seriesIndexBadge,
                        eInkContrastBorder = true,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(4.dp),
                    )
                }
                if (isContinueReading) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(
                                start = coverBorderWidth,
                                end = coverBorderWidth,
                                bottom = coverBorderWidth,
                            )
                            .then(
                                if (!style.isTonal) {
                                    Modifier
                                        .drawBehind {
                                            drawRect(
                                                color = colors.background,
                                                topLeft = Offset.Zero,
                                                size = Size(size.width, 1.dp.toPx()),
                                            )
                                        }
                                        .padding(top = 1.dp)
                                } else {
                                    Modifier
                                },
                            )
                            .background(colors.accent)
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = "CONTINUE",
                            style = EInkTypography.caption.copy(
                                color = colors.onAccent,
                                fontWeight = FontWeight.Bold,
                                fontSize = 9.sp,
                                lineHeight = 11.sp,
                            ),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        BasicText(
            text = book.title.ifBlank { "Untitled Book" },
            style = EInkTypography.caption.copy(
                color = colors.ink,
                fontWeight = FontWeight.Bold,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(2.dp))

        val progress = book.bookListProgress
        BookGridFooterRow(
            progress = progress,
            label = EInkFormatters.formatBookStatusLabel(book, isDownloading),
            trailingIcons = {
                if (book.isFavorite) {
                    HeartGlyph(
                        filled = true,
                        color = colors.accent,
                        modifier = Modifier.size(10.dp),
                        contentDescription = "Favorite",
                    )
                }
                if (!book.isDownloaded && !isDownloading && progress <= 0f) {
                    CloudDownloadGlyph(
                        color = colors.inkSecondary,
                        modifier = Modifier.size(11.dp),
                    )
                }
            },
        )
    }
}

@Composable
internal fun SeriesStackGridCell(
    stack: BookLibraryItem.SeriesStack,
    nonEInkMode: Boolean,
    onClick: () -> Unit,
    peekCachedCover: (String) -> Bitmap?,
    loadCoverBitmap: suspend (ReaderDocumentEntity) -> Bitmap?,
    scrollable: Boolean = false,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val coverBorderWidth = style.subtleBorderWidth
    val rep = stack.representativeBook
    val coverBitmap by produceState<Bitmap?>(
        initialValue = peekCachedCover(rep.id),
        key1 = rep.id,
        key2 = rep.localCoverPath,
        key3 = nonEInkMode,
    ) {
        value = peekCachedCover(rep.id) ?: loadCoverBitmap(rep)
    }

    Column(
        modifier = Modifier
            .then(if (scrollable) Modifier.fillMaxWidth() else Modifier.fillMaxSize())
            .eInkClickable(
                contentDescription = "${stack.seriesName}, ${stack.totalCount} books",
                onClick = onClick,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .then(
                    if (scrollable) {
                        Modifier
                            .fillMaxWidth()
                            .aspectRatio(2f / 3f)
                    } else {
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .aspectRatio(2f / 3f, matchHeightConstraintsFirst = !scrollable)
                    .then(if (scrollable) Modifier.fillMaxSize() else Modifier),
            ) {
                // Back-most stacked card edge (6.dp top-right step)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(start = 6.dp, bottom = 6.dp)
                        .background(colors.surface)
                        .border(width = coverBorderWidth, color = colors.border),
                )
                // Middle stacked card edge (3.dp top-right step)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(start = 3.dp, top = 3.dp, end = 3.dp, bottom = 3.dp)
                        .background(colors.surface)
                        .border(width = coverBorderWidth, color = colors.border),
                )
                // Front representative book cover
                val loadedCoverBg = resolveCoverSurfaceColor(colors, style)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = 6.dp, end = 6.dp)
                        .border(width = coverBorderWidth, color = colors.border)
                        // Never invert covers in Night Mode; keep paper-white backing on E-Ink and surfaceSubtle in tonal mode
                        .background(if (coverBitmap != null) loadedCoverBg else colors.surface),
                    contentAlignment = Alignment.Center,
                ) {
                    val bmp = coverBitmap
                    if (bmp != null) {
                        val imageBmp = remember(bmp) { bmp.asImageBitmap() }
                        Image(
                            bitmap = imageBmp,
                            contentDescription = stack.seriesName,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        BookCoverFallback(
                            title = stack.seriesName,
                            author = stack.primaryAuthor,
                        )
                    }
                    BookCountBadge(
                        text = "${stack.totalCount} BOOKS",
                        eInkContrastBorder = true,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(4.dp),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        BasicText(
            text = stack.seriesName.ifBlank { "Series" },
            style = EInkTypography.caption.copy(
                color = colors.ink,
                fontWeight = FontWeight.Bold,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(2.dp))

        val stackProgress = if (stack.totalCount > 0) {
            (stack.doneCount.toFloat() / stack.totalCount.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        val nextIndexLabel = EInkFormatters.formatSeriesIndexLabel(stack.nextBook?.seriesIndex)
        val metaLabel = if (nextIndexLabel.isNotEmpty()) {
            "${stack.doneCount}/${stack.totalCount} · $nextIndexLabel"
        } else {
            "${stack.doneCount}/${stack.totalCount}"
        }

        BookGridFooterRow(
            progress = stackProgress,
            label = metaLabel,
        )
    }
}

@Composable
private fun BookGridFooterRow(
    progress: Float,
    label: String,
    trailingIcons: (@Composable () -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            BookCoverProgressBar(
                progress = progress,
                modifier = Modifier
                    .testTag("book_grid_progress_bar")
                    .then(if (progress > 0f) Modifier.widthIn(min = 24.dp) else Modifier),
            )
            trailingIcons?.invoke()
            BasicText(
                text = label,
                style = EInkTypography.caption.copy(
                    color = colors.inkSecondary,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        },
    ) { measurables, constraints ->
        val totalWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
        val gapPx = 5.dp.roundToPx()
        val totalGapsPx = gapPx * (measurables.size - 1).coerceAtLeast(0)
        val iconMeasurables = if (measurables.size > 2) measurables.subList(1, measurables.size - 1) else emptyList()
        val iconPlaceables = iconMeasurables.map {
            it.measure(constraints.copy(minWidth = 0, minHeight = 0))
        }
        val iconsWidth = iconPlaceables.sumOf { it.width }
        val minBarPx = if (progress > 0f) {
            minOf(24.dp.roundToPx(), (totalWidth - iconsWidth - totalGapsPx).coerceAtLeast(0))
        } else {
            0
        }
        val maxLabelPx = (totalWidth - iconsWidth - totalGapsPx - minBarPx).coerceAtLeast(0)
        val labelPlaceable = measurables.last().measure(
            constraints.copy(minWidth = 0, maxWidth = maxLabelPx, minHeight = 0),
        )
        val barWidth = (totalWidth - iconsWidth - totalGapsPx - labelPlaceable.width).coerceAtLeast(0)
        val barPlaceable = measurables.first().measure(
            Constraints(
                minWidth = barWidth,
                maxWidth = barWidth,
                minHeight = 0,
                maxHeight = constraints.maxHeight,
            ),
        )
        val layoutHeight = maxOf(
            barPlaceable.height,
            labelPlaceable.height,
            iconPlaceables.maxOfOrNull { it.height } ?: 0,
        )
        layout(totalWidth, layoutHeight) {
            var x = 0
            barPlaceable.placeRelative(x, (layoutHeight - barPlaceable.height) / 2)
            x += barPlaceable.width + gapPx
            for (icon in iconPlaceables) {
                icon.placeRelative(x, (layoutHeight - icon.height) / 2)
                x += icon.width + gapPx
            }
            labelPlaceable.placeRelative(x, (layoutHeight - labelPlaceable.height) / 2)
        }
    }
}

@Preview(widthDp = 320, heightDp = 437, showBackground = true)
@Composable
internal fun BooksTwoByTwoGridPageKompaktPreview() {
    val expanse1 = ReaderDocumentEntity(
        id = "b1",
        kind = DocumentKinds.BOOK,
        location = DocumentLocations.LATER,
        shelf = "currently_reading",
        title = "Caliban's War",
        author = "James S. A. Corey",
        seriesName = "The Expanse",
        seriesIndex = 2f,
        readingProgress = 0.42f,
        isDownloaded = true,
    )
    val stack = BookLibraryItem.SeriesStack(
        seriesKey = "the expanse",
        seriesName = "The Expanse",
        books = listOf(expanse1),
        representativeBook = expanse1,
        totalCount = 9,
        doneCount = 1,
        readingCount = 1,
        hasReadingBook = true,
        activityTimestampMs = 100L,
        addedAtMs = 100L,
    )
    val single = BookLibraryItem.SingleBook(
        book = ReaderDocumentEntity(
            id = "b2",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            shelf = "did_not_finish",
            title = "The Name of the Wind",
            author = "Patrick Rothfuss",
            seriesName = "Kingkiller",
            seriesIndex = 1f,
            readingProgress = 0.34f,
            isFavorite = true,
        ),
        seriesKey = "kingkiller",
    )
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            BooksTwoByTwoGridPage(
                items = listOf(stack, single),
                nonEInkMode = false,
                activeDownloads = emptySet(),
                onOpenDocument = {},
                onOpenSeriesStack = {},
                onOpenBookDetails = {},
                peekCachedCover = { null },
                loadCoverBitmap = { null },
            )
        }
    }
}
