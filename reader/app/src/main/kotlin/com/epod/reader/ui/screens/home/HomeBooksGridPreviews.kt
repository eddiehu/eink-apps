package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity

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

@Preview(widthDp = 320, heightDp = 437, showBackground = true)
@Composable
internal fun BooksThreeByTwoGridPageKompaktPreview() {
    val continueBook = ReaderDocumentEntity(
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
        books = listOf(continueBook),
        representativeBook = continueBook,
        totalCount = 9,
        doneCount = 1,
        readingCount = 1,
        hasReadingBook = true,
        activityTimestampMs = 100L,
        addedAtMs = 100L,
    )
    val favoriteDnf = BookLibraryItem.SingleBook(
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
    val cloudBook = BookLibraryItem.SingleBook(
        book = ReaderDocumentEntity(
            id = "b3",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "want_to_read",
            title = "Dune",
            author = "Frank Herbert",
            isDownloaded = false,
        ),
    )
    val finishedBook = BookLibraryItem.SingleBook(
        book = ReaderDocumentEntity(
            id = "b4",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            shelf = "finished",
            title = "Piranesi",
            author = "Susanna Clarke",
            readingProgress = 1f,
            isDownloaded = true,
        ),
    )
    val readingSolo = BookLibraryItem.SingleBook(
        book = ReaderDocumentEntity(
            id = "b5",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Project Hail Mary",
            author = "Andy Weir",
            readingProgress = 0.78f,
            isDownloaded = true,
        ),
    )
    val items = listOf(
        BookLibraryItem.SingleBook(
            book = continueBook,
            seriesKey = "the expanse",
            seriesTotalCount = 3,
        ),
        stack,
        favoriteDnf,
        cloudBook,
        finishedBook,
        readingSolo,
    )
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            BooksThreeByTwoGridPage(
                items = items,
                nonEInkMode = false,
                activeDownloads = emptySet(),
                onOpenDocument = {},
                onOpenSeriesStack = {},
                onOpenBookDetails = {},
                peekCachedCover = { null },
                loadCoverBitmap = { null },
                continueReadingBookId = continueBook.id,
            )
        }
    }
}
