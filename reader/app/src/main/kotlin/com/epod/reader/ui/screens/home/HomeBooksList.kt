package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkCombinedClickable
import com.epod.eink.ui.theme.DayEInkColors
import com.epod.eink.ui.theme.EInkColors
import com.epod.eink.ui.theme.EInkStyle
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.ui.components.CloudDownloadGlyph
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.HeartGlyph
import com.epod.reader.ui.components.MoreHorizontalGlyph
import com.epod.reader.ui.components.SeriesStackGlyph

@Composable
internal fun BooksSixRowListPage(
    items: List<BookLibraryItem>,
    activeDownloads: Set<String>,
    isInsideSeriesStack: Boolean,
    horizontalPadding: Dp = 12.dp,
    continueReadingBookId: String? = null,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
    onOpenSeriesStack: (String) -> Unit,
    onOpenBookDetails: (String) -> Unit,
) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val adaptiveRowsPerPage = computeAdaptiveBookListRowsPerPage(
            availableHeightDp = maxHeight.value,
            fontScale = density.fontScale,
        )
        val rowLayout = computeBookListRowLayout(
            availableHeightDp = maxHeight.value,
            fontScale = density.fontScale,
            rowsPerPage = adaptiveRowsPerPage,
        )
        val titleMaxLines = rowLayout.titleMaxLines
        val verticalPadding = rowLayout.verticalPaddingDp.dp
        val rowGap = rowLayout.rowGapDp.dp

        if (items.size > adaptiveRowsPerPage) {
            val minSlotDp = (37f * density.fontScale.coerceAtLeast(0.85f) + 6f).dp
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                items.forEachIndexed { index, item ->
                    if (index > 0) EInkDivider(thickness = 1.dp)
                    BookListRow(
                        item = item,
                        activeDownloads = activeDownloads,
                        isInsideSeriesStack = isInsideSeriesStack,
                        titleMaxLines = titleMaxLines,
                        verticalPadding = verticalPadding,
                        rowGap = rowGap,
                        horizontalPadding = horizontalPadding,
                        continueReadingBookId = continueReadingBookId,
                        onOpenDocument = onOpenDocument,
                        onOpenSeriesStack = onOpenSeriesStack,
                        onOpenBookDetails = onOpenBookDetails,
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = minSlotDp),
                    )
                }
            }
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                for (slot in 0 until adaptiveRowsPerPage) {
                    if (slot > 0) {
                        EInkDivider(thickness = 1.dp)
                    }
                    val rowModifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                    val item = items.getOrNull(slot)
                    if (item != null) {
                        BookListRow(
                            item = item,
                            activeDownloads = activeDownloads,
                            isInsideSeriesStack = isInsideSeriesStack,
                            titleMaxLines = titleMaxLines,
                            verticalPadding = verticalPadding,
                            rowGap = rowGap,
                            horizontalPadding = horizontalPadding,
                            continueReadingBookId = continueReadingBookId,
                            onOpenDocument = onOpenDocument,
                            onOpenSeriesStack = onOpenSeriesStack,
                            onOpenBookDetails = onOpenBookDetails,
                            modifier = rowModifier,
                        )
                    } else {
                        Spacer(modifier = rowModifier)
                    }
                }
            }
        }
    }
}

@Composable
internal fun BookListRow(
    item: BookLibraryItem,
    activeDownloads: Set<String>,
    isInsideSeriesStack: Boolean,
    titleMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
    onOpenSeriesStack: (String) -> Unit,
    onOpenBookDetails: (String) -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
    continueReadingBookId: String? = null,
) {
    when (item) {
        is BookLibraryItem.SingleBook -> {
            SingleBookListRow(
                book = item.book,
                isDownloading = item.book.id in activeDownloads,
                isContinueReading = item.book.id == continueReadingBookId,
                isInsideSeriesStack = isInsideSeriesStack,
                seriesTotalCount = item.seriesTotalCount,
                titleMaxLines = titleMaxLines,
                verticalPadding = verticalPadding,
                rowGap = rowGap,
                horizontalPadding = horizontalPadding,
                onOpenBook = { onOpenDocument(item.book) },
                onOpenSeries = if (
                    item.book.id == continueReadingBookId &&
                    !isInsideSeriesStack &&
                    item.seriesKey.isNotEmpty() &&
                    item.seriesTotalCount >= 2
                ) {
                    { onOpenSeriesStack(item.seriesKey) }
                } else {
                    null
                },
                onOpenDetails = { onOpenBookDetails(item.book.id) },
                modifier = modifier,
            )
        }

        is BookLibraryItem.SeriesStack -> {
            SeriesStackListRow(
                stack = item,
                titleMaxLines = titleMaxLines,
                verticalPadding = verticalPadding,
                rowGap = rowGap,
                horizontalPadding = horizontalPadding,
                onOpenStack = { onOpenSeriesStack(item.seriesKey) },
                modifier = modifier,
            )
        }
    }
}

@Composable
private fun SingleBookListRow(
    book: ReaderDocumentEntity,
    isDownloading: Boolean,
    isContinueReading: Boolean,
    isInsideSeriesStack: Boolean,
    seriesTotalCount: Int = 0,
    titleMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    horizontalPadding: Dp,
    onOpenBook: () -> Unit,
    onOpenSeries: (() -> Unit)? = null,
    onOpenDetails: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val indexLabel = EInkFormatters.formatSeriesIndexLabel(book.seriesIndex)
    val baseTitle = book.title.ifBlank { "Untitled Book" }
    val displayTitle = if (isInsideSeriesStack && indexLabel.isNotEmpty()) {
        "$indexLabel · $baseTitle"
    } else {
        baseTitle
    }
    val seriesMeta = if (!isInsideSeriesStack && book.seriesName.isNotBlank()) {
        if (indexLabel.isNotEmpty()) "${book.seriesName.trim()} $indexLabel" else book.seriesName.trim()
    } else {
        null
    }
    val statusLabel = EInkFormatters.formatBookStatusLabel(book, isDownloading)
    val metaLine = listOfNotNull(
        book.author.trim().takeIf { it.isNotEmpty() },
        seriesMeta,
        statusLabel,
    ).joinToString(" · ")

    Box(
        modifier = modifier
            .then(
                if (isContinueReading) {
                    Modifier.drawBehind {
                        drawRect(
                            color = colors.accent,
                            topLeft = Offset.Zero,
                            size = Size(4.dp.toPx(), size.height),
                        )
                    }
                } else {
                    Modifier
                },
            )
            .eInkCombinedClickable(
                contentDescription = if (isContinueReading) {
                    EInkFormatters.formatContinueReadingContentDescription(book, isDownloading)
                } else {
                    displayTitle
                },
                onLongClick = onOpenDetails,
                onClick = onOpenBook,
            )
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(rowGap, Alignment.CenterVertically),
            ) {
                val titleStyle = EInkTypography.rowTitle.copy(
                    color = colors.ink,
                    fontFeatureSettings = if (isInsideSeriesStack && indexLabel.isNotEmpty()) "tnum" else null,
                )
                if (isContinueReading) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        BasicText(
                            text = displayTitle,
                            style = titleStyle,
                            maxLines = titleMaxLines.coerceIn(1, 2),
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        ContinueReadingBadge(
                            horizontalPadding = 5.dp,
                            fontSize = 10.sp,
                            lineHeight = 13.sp,
                        )
                    }
                } else {
                    BasicText(
                        text = displayTitle,
                        style = titleStyle,
                        maxLines = titleMaxLines.coerceIn(1, 2),
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (book.isFavorite) {
                        HeartGlyph(
                            filled = true,
                            color = colors.accent,
                            modifier = Modifier.size(11.dp),
                            contentDescription = "Favorite",
                        )
                    }
                    if (!book.isDownloaded && !isDownloading && book.bookListProgress <= 0f) {
                        CloudDownloadGlyph(
                            color = colors.inkSecondary,
                            modifier = Modifier.size(11.dp),
                        )
                    }
                    BasicText(
                        text = metaLine,
                        style = EInkTypography.caption.copy(
                            color = colors.inkSecondary,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onOpenSeries != null) {
                    val seriesName = book.seriesName.trim().ifEmpty { "books" }
                    EInkIconButton(
                        contentDescription = "View series $seriesName, $seriesTotalCount books",
                        onClick = onOpenSeries,
                        buttonSize = 32.dp,
                        borderWidth = EInkTheme.style.subtleBorderWidth,
                        modifier = Modifier.size(32.dp),
                    ) { fgColor ->
                        SeriesStackGlyph(
                            color = fgColor,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                EInkIconButton(
                    contentDescription = "Book details for $baseTitle",
                    onClick = onOpenDetails,
                    buttonSize = 32.dp,
                    borderWidth = EInkTheme.style.subtleBorderWidth,
                    modifier = Modifier.size(32.dp),
                ) { fgColor ->
                    MoreHorizontalGlyph(
                        color = fgColor,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SeriesStackListRow(
    stack: BookLibraryItem.SeriesStack,
    titleMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    horizontalPadding: Dp,
    onOpenStack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val nextBook = stack.nextBook
    val nextIdx = EInkFormatters.formatSeriesIndexLabel(nextBook?.seriesIndex)
    val nextText = nextBook?.let { nb ->
        val nbTitle = nb.title.ifBlank { "Untitled" }
        if (nextIdx.isNotEmpty()) "Next: $nextIdx $nbTitle" else "Next: $nbTitle"
    }
    val metaLine = listOfNotNull(
        stack.primaryAuthor.trim().takeIf { it.isNotEmpty() },
        "${stack.doneCount}/${stack.totalCount} done",
        nextText,
    ).joinToString(" · ")

    Box(
        modifier = modifier
            .eInkClickable(
                contentDescription = "${stack.seriesName}, ${stack.totalCount} books",
                onClick = onOpenStack,
            )
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(rowGap, Alignment.CenterVertically),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BasicText(
                    text = stack.seriesName,
                    style = EInkTypography.rowTitle.copy(color = colors.ink),
                    maxLines = titleMaxLines.coerceIn(1, 2),
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                BookCountBadge(
                    text = "${stack.totalCount} BOOKS",
                    horizontalPadding = 5.dp,
                    fontSize = 10.sp,
                    lineHeight = 13.sp,
                )
            }
            BasicText(
                text = metaLine,
                style = EInkTypography.caption.copy(
                    color = colors.inkSecondary,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

internal fun resolveCoverSurfaceColor(
    colors: EInkColors,
    style: EInkStyle,
): Color = if (style.isTonal) colors.surfaceSubtle else DayEInkColors.background

@Composable
internal fun BookCountBadge(
    text: String,
    modifier: Modifier = Modifier,
    eInkContrastBorder: Boolean = false,
    horizontalPadding: Dp = 4.dp,
    fontSize: TextUnit = 9.sp,
    lineHeight: TextUnit = 11.sp,
    leadingIcon: (@Composable (Color) -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val badgeBg = if (style.isTonal) colors.surfaceSubtle else colors.ink
    val badgeFg = if (style.isTonal) colors.ink else colors.background
    val borderColor = when {
        style.isTonal -> colors.border
        eInkContrastBorder -> colors.background
        else -> null
    }
    Box(
        modifier = modifier
            .background(badgeBg)
            .then(
                if (borderColor != null) {
                    Modifier.border(width = 1.dp, color = borderColor)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = horizontalPadding, vertical = 1.dp),
    ) {
        val textStyle = EInkTypography.caption.copy(
            color = badgeFg,
            fontWeight = FontWeight.Bold,
            fontSize = fontSize,
            lineHeight = lineHeight,
            fontFeatureSettings = "tnum",
        )
        if (leadingIcon != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                leadingIcon(badgeFg)
                BasicText(
                    text = text,
                    style = textStyle,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            BasicText(
                text = text,
                style = textStyle,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun BookCoverProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val clampedProgress = progress.coerceIn(0f, 1f)
    Box(
        modifier = modifier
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
        if (clampedProgress > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(clampedProgress)
                    .background(colors.accent),
            )
        }
    }
}

@Preview(widthDp = 320, heightDp = 437, showBackground = true)
@Composable
internal fun BooksSixRowListPageKompaktPreview() {
    val book1 = ReaderDocumentEntity(
        id = "b1",
        kind = DocumentKinds.BOOK,
        location = DocumentLocations.LATER,
        shelf = "currently_reading",
        title = "Leviathan Wakes",
        author = "James S. A. Corey",
        seriesName = "The Expanse",
        seriesIndex = 1f,
        readingProgress = 0.42f,
        isDownloaded = true,
        isFavorite = true,
    )
    val book2 = ReaderDocumentEntity(
        id = "b2",
        kind = DocumentKinds.BOOK,
        location = DocumentLocations.LATER,
        shelf = "want_to_read",
        title = "Caliban's War",
        author = "James S. A. Corey",
        seriesName = "The Expanse",
        seriesIndex = 2f,
        isDownloaded = false,
    )
    val stack = BookLibraryItem.SeriesStack(
        seriesKey = "the expanse",
        seriesName = "The Expanse",
        books = listOf(book1, book2),
        representativeBook = book1,
        totalCount = 9,
        doneCount = 2,
        readingCount = 1,
        hasReadingBook = true,
        activityTimestampMs = 100L,
        addedAtMs = 100L,
    )
    val single = BookLibraryItem.SingleBook(
        book = ReaderDocumentEntity(
            id = "b3",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            shelf = "did_not_finish",
            title = "The Name of the Wind",
            author = "Patrick Rothfuss",
            seriesName = "Kingkiller",
            seriesIndex = 1f,
            readingProgress = 0.34f,
        ),
        seriesKey = "kingkiller",
    )
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            BooksSixRowListPage(
                items = listOf(stack, single),
                activeDownloads = emptySet(),
                isInsideSeriesStack = false,
                onOpenDocument = {},
                onOpenSeriesStack = {},
                onOpenBookDetails = {},
            )
        }
    }
}
