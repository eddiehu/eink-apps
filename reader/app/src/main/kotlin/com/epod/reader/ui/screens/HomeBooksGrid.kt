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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkCombinedClickable
import com.epod.eink.ui.theme.DayEInkColors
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
) {
    when (item) {
        is BookLibraryItem.SingleBook -> {
            BookGridCell(
                book = item.book,
                nonEInkMode = nonEInkMode,
                isDownloading = item.book.id in activeDownloads,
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
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val coverBorderWidth = if (style.isTonal) 1.dp else 1.5.dp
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
                contentDescription = book.title.ifBlank { "Untitled Book" },
                onLongClick = onLongClick,
                onClick = onClick,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val loadedCoverBg = if (style.isTonal) colors.surfaceSubtle else DayEInkColors.background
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
                if (seriesIndexBadge.isNotEmpty()) {
                    CoverCornerBadge(
                        text = seriesIndexBadge,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(4.dp),
                    )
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
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp)
                    .background(colors.trackUnfilled)
                    .then(
                        if (style.trackBorderWidth > 0.dp) {
                            Modifier.border(width = 1.dp, color = colors.border)
                        } else {
                            Modifier
                        },
                    ),
            ) {
                if (progress > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(progress)
                            .background(colors.accent),
                    )
                }
            }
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
            BasicText(
                text = EInkFormatters.formatBookStatusLabel(book, isDownloading),
                style = EInkTypography.caption.copy(
                    color = colors.inkSecondary,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
            )
        }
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
    val coverBorderWidth = if (style.isTonal) 1.dp else 1.5.dp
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
                val loadedCoverBg = if (style.isTonal) colors.surfaceSubtle else DayEInkColors.background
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
                    CoverCornerBadge(
                        text = "${stack.totalCount} BOOKS",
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

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp)
                    .background(colors.trackUnfilled)
                    .then(
                        if (style.trackBorderWidth > 0.dp) {
                            Modifier.border(width = 1.dp, color = colors.border)
                        } else {
                            Modifier
                        },
                    ),
            ) {
                if (stackProgress > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(stackProgress)
                            .background(colors.accent),
                    )
                }
            }
            BasicText(
                text = metaLabel,
                style = EInkTypography.caption.copy(
                    color = colors.inkSecondary,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun CoverCornerBadge(
    text: String,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val badgeBg = if (style.isTonal) colors.surfaceSubtle else colors.ink
    val badgeFg = if (style.isTonal) colors.ink else colors.background
    val badgeBorder = if (style.isTonal) colors.border else colors.background
    Box(
        modifier = modifier
            .background(badgeBg)
            .border(width = 1.dp, color = badgeBorder)
            .padding(horizontal = 4.dp, vertical = 1.dp),
    ) {
        BasicText(
            text = text,
            style = EInkTypography.caption.copy(
                color = badgeFg,
                fontWeight = FontWeight.Bold,
                fontSize = 9.sp,
                lineHeight = 11.sp,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
        )
    }
}

@Preview(widthDp = 320, heightDp = 437, showBackground = true)
@Composable
private fun BooksTwoByTwoGridPageKompaktPreview() {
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
