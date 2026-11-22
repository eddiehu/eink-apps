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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.theme.DayEInkColors
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.ui.components.BookCoverFallback
import com.epod.reader.ui.components.CloudDownloadGlyph
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.HeartGlyph

@Composable
internal fun BooksTwoByTwoGridPage(
    books: List<ReaderDocumentEntity>,
    nonEInkMode: Boolean,
    activeDownloads: Set<String>,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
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
                    val book = books.getOrNull(colIdx)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    ) {
                        if (book != null) {
                            key(book.id, nonEInkMode) {
                                BookGridCell(
                                    book = book,
                                    nonEInkMode = nonEInkMode,
                                    isDownloading = book.id in activeDownloads,
                                    onClick = { onOpenDocument(book) },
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
                            val book = books.getOrNull(rowIdx * 2 + colIdx)
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                            ) {
                                if (book != null) {
                                    key(book.id, nonEInkMode) {
                                        BookGridCell(
                                            book = book,
                                            nonEInkMode = nonEInkMode,
                                            isDownloading = book.id in activeDownloads,
                                            onClick = { onOpenDocument(book) },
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
internal fun BookGridCell(
    book: ReaderDocumentEntity,
    nonEInkMode: Boolean,
    isDownloading: Boolean,
    onClick: () -> Unit,
    peekCachedCover: (String) -> Bitmap?,
    loadCoverBitmap: suspend (ReaderDocumentEntity) -> Bitmap?,
    scrollable: Boolean = false,
) {
    val colors = EInkTheme.colors
    val coverBitmap by produceState<Bitmap?>(
        initialValue = peekCachedCover(book.id),
        key1 = book.id,
        key2 = book.localCoverPath,
        key3 = nonEInkMode,
    ) {
        value = peekCachedCover(book.id) ?: loadCoverBitmap(book)
    }

    Column(
        modifier = Modifier
            .then(if (scrollable) Modifier.fillMaxWidth() else Modifier.fillMaxSize())
            .eInkClickable(onClick = onClick),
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
                    .then(if (scrollable) Modifier.fillMaxSize() else Modifier)
                    .border(width = 1.5.dp, color = colors.ink)
                    // Never invert covers in Night Mode; keep paper-white backing behind monochrome art
                    .background(if (coverBitmap != null) DayEInkColors.background else colors.background),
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

        val progress = book.readingProgress.coerceIn(0f, 1f)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp)
                    .border(width = 1.dp, color = colors.ink)
                    .background(colors.background),
            ) {
                if (progress > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(progress)
                            .background(colors.ink),
                    )
                }
            }
            if (book.isFavorite) {
                HeartGlyph(
                    filled = true,
                    color = colors.ink,
                    modifier = Modifier.size(10.dp),
                    contentDescription = "Favorite",
                )
            }
            if (!book.isDownloaded && !isDownloading && progress <= 0f) {
                CloudDownloadGlyph(
                    color = colors.ink,
                    modifier = Modifier.size(11.dp),
                )
            }
            BasicText(
                text = EInkFormatters.formatBookStatusLabel(book, isDownloading),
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
}
