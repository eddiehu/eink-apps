package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.ui.state.ConfirmAction

@Preview(widthDp = 320, heightDp = 440, showBackground = true)
@Composable
internal fun FinalPageInlineActionBarKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(EInkTheme.colors.background)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FinalPageInlineActionBar(
                doc = ReaderDocumentEntity(
                    id = "preview_feed_fetch",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Feed Article With Fetch Full Article",
                    isFavorite = false,
                ),
                onCompleteAction = {},
                onMarkFeedUnseen = {},
                onToggleFavorite = {},
                showFetchFullArticle = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
            )
            FinalPageInlineActionBar(
                doc = ReaderDocumentEntity(
                    id = "preview_feed_unfav",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Unfavorited Feed Article",
                    isFavorite = false,
                ),
                onCompleteAction = {},
                onMarkFeedUnseen = {},
                onToggleFavorite = {},
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
            )
            FinalPageInlineActionBar(
                doc = ReaderDocumentEntity(
                    id = "preview_feed_fav",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Favorited Feed Article",
                    isFavorite = true,
                ),
                onCompleteAction = {},
                onMarkFeedUnseen = {},
                onToggleFavorite = {},
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
            )
            FinalPageInlineActionBar(
                doc = ReaderDocumentEntity(
                    id = "preview_later",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Saved Article",
                    isFavorite = false,
                ),
                onCompleteAction = {},
                onMarkFeedUnseen = {},
                onToggleFavorite = {},
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
            )
            FinalPageInlineActionBar(
                doc = ReaderDocumentEntity(
                    id = "preview_archive",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.ARCHIVE,
                    title = "Archived Article",
                    isFavorite = false,
                ),
                onCompleteAction = {},
                onMarkFeedUnseen = {},
                onToggleFavorite = {},
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
            )
            FinalPageInlineActionBar(
                doc = ReaderDocumentEntity(
                    id = "preview_book_active",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "currently_reading",
                    title = "Active Book",
                    isFavorite = false,
                ),
                onCompleteAction = {},
                onMarkFeedUnseen = {},
                onToggleFavorite = {},
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
            )
            FinalPageInlineActionBar(
                doc = ReaderDocumentEntity(
                    id = "preview_book_done",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.ARCHIVE,
                    shelf = "finished",
                    title = "Done Book",
                    isFavorite = true,
                ),
                onCompleteAction = {},
                onMarkFeedUnseen = {},
                onToggleFavorite = {},
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
            )
        }
    }
}

@Preview(name = "Top Bar · Feed Actions · Kompakt", widthDp = 320, heightDp = 56, showBackground = true)
@Composable
internal fun ReaderTopOverlayBarFeedSixActionsKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(EInkTheme.colors.background),
        ) {
            ReaderTopOverlayBar(
                doc = ReaderDocumentEntity(
                    id = "preview_feed",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Why E-Ink Typography Still Matters for Deep Reading",
                    sourceUrl = "https://example.com/eink-typography",
                    isFavorite = true,
                ),
                hasToc = false,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
                onBack = {},
                onShare = {},
            )
        }
    }
}

@Preview(name = "Top Bar · Book Status · Kompakt", widthDp = 320, heightDp = 56, showBackground = true)
@Composable
internal fun ReaderTopOverlayBarBookStatusKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        EInkPickerHost {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(EInkTheme.colors.background),
            ) {
                ReaderTopOverlayBar(
                    doc = ReaderDocumentEntity(
                        id = "preview_book",
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        shelf = "currently_reading",
                        title = "Leviathan Wakes",
                        isFavorite = true,
                    ),
                    hasToc = true,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    onBack = {},
                )
            }
        }
    }
}

@Preview(name = "Top Bar · Confirm · Kompakt", widthDp = 320, heightDp = 56, showBackground = true)
@Composable
internal fun ReaderTopOverlayBarConfirmKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(EInkTheme.colors.background),
        ) {
            ReaderTopOverlayBar(
                doc = ReaderDocumentEntity(
                    id = "preview_article",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Archive This Article",
                ),
                hasToc = false,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.ARCHIVE_ARTICLE,
                onBack = {},
            )
        }
    }
}
