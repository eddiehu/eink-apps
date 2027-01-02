package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.CheckmarkGlyph
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.rememberResponsiveUiSpacing
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.ui.components.BookmarkGlyph
import com.epod.reader.ui.components.EyeOffGlyph
import com.epod.reader.ui.components.HeartGlyph
import com.epod.reader.ui.components.RestartGlyph

@Composable
internal fun ReaderStatusBox(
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
internal fun ReaderErrorBox(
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
                color = colors.danger,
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

internal enum class FinalPageActionGlyph {
    EYE_OFF,
    CHECKMARK,
    BOOKMARK,
    RESTART,
}

internal data class FinalPageFavoriteButtonSpec(
    val label: String,
    val contentDescription: String,
    val filled: Boolean,
    val heartFilled: Boolean,
)

internal fun resolveFinalPageFavoriteButtonSpec(
    isFavorite: Boolean,
): FinalPageFavoriteButtonSpec = if (isFavorite) {
    FinalPageFavoriteButtonSpec(
        label = "Favorited",
        contentDescription = "Remove from favorites",
        filled = true,
        heartFilled = true,
    )
} else {
    FinalPageFavoriteButtonSpec(
        label = "Favorite",
        contentDescription = "Add to favorites",
        filled = false,
        heartFilled = false,
    )
}

internal data class FinalPagePrimaryActionSpec(
    val label: String,
    val contentDescription: String,
    val glyph: FinalPageActionGlyph,
)

internal fun resolveFinalPagePrimaryActionSpec(
    doc: ReaderDocumentEntity,
): FinalPagePrimaryActionSpec = when {
    doc.isFeed -> FinalPagePrimaryActionSpec(
        label = "Unread",
        contentDescription = "Mark unread",
        glyph = FinalPageActionGlyph.EYE_OFF,
    )
    doc.isDoneBook -> FinalPagePrimaryActionSpec(
        label = "Read Again",
        contentDescription = "Read book again",
        glyph = FinalPageActionGlyph.RESTART,
    )
    doc.isBook -> FinalPagePrimaryActionSpec(
        label = "Finish",
        contentDescription = "Mark book finished",
        glyph = FinalPageActionGlyph.CHECKMARK,
    )
    doc.isArchived -> FinalPagePrimaryActionSpec(
        label = "Saved",
        contentDescription = "Move article to Saved",
        glyph = FinalPageActionGlyph.BOOKMARK,
    )
    else -> FinalPagePrimaryActionSpec(
        label = "Archive",
        contentDescription = "Archive article",
        glyph = FinalPageActionGlyph.CHECKMARK,
    )
}

internal fun resolveFinalPageFooterReserveDp(showFetchFullArticle: Boolean): Int = 56

internal fun resolveFinalPageActionBarHeightDp(showFetchFullArticle: Boolean): Int = 52

@Composable
private fun FinalPageActionGlyphIcon(
    glyph: FinalPageActionGlyph,
    color: Color,
    size: Dp,
) {
    when (glyph) {
        FinalPageActionGlyph.EYE_OFF -> EyeOffGlyph(
            color = color,
            modifier = Modifier.size(size),
        )
        FinalPageActionGlyph.CHECKMARK -> CheckmarkGlyph(
            color = color,
            modifier = Modifier.size(size),
        )
        FinalPageActionGlyph.BOOKMARK -> BookmarkGlyph(
            color = color,
            modifier = Modifier.size(size),
        )
        FinalPageActionGlyph.RESTART -> RestartGlyph(
            color = color,
            modifier = Modifier.size(size),
        )
    }
}

@Composable
internal fun FinalPageInlineActionBar(
    doc: ReaderDocumentEntity,
    onCompleteAction: () -> Unit,
    onMarkFeedUnseen: () -> Unit,
    onToggleFavorite: () -> Unit = {},
    showFetchFullArticle: Boolean = false,
    isFetchingFullArticle: Boolean = false,
    onFetchFullArticle: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val uiSpacing = rememberResponsiveUiSpacing()
    val favoriteSpec = resolveFinalPageFavoriteButtonSpec(doc.isFavorite)
    val primarySpec = resolveFinalPagePrimaryActionSpec(doc)
    val actionButtonTextStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold)
    val actionButtonPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
    val primaryOnClick = if (doc.isFeed) onMarkFeedUnseen else onCompleteAction

    Box(
        modifier = modifier.background(colors.background),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = if (uiSpacing.isExpanded) 420.dp else 360.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(uiSpacing.buttonSpacingDp),
        ) {
            if (showFetchFullArticle) {
                EInkButton(
                    text = if (isFetchingFullArticle) "Fetching full article…" else "Fetch full article",
                    contentDescription = "Fetch full article",
                    onClick = onFetchFullArticle,
                    enabled = !isFetchingFullArticle,
                    filled = false,
                    minHeight = 40.dp,
                    contentPadding = actionButtonPadding,
                    textStyle = actionButtonTextStyle,
                    modifier = Modifier.weight(1f),
                )
                EInkIconButton(
                    contentDescription = favoriteSpec.contentDescription,
                    onClick = onToggleFavorite,
                    filled = favoriteSpec.filled,
                    buttonSize = 40.dp,
                    icon = { fgColor ->
                        HeartGlyph(
                            filled = favoriteSpec.heartFilled,
                            color = fgColor,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                )
                EInkIconButton(
                    contentDescription = primarySpec.contentDescription,
                    onClick = primaryOnClick,
                    filled = false,
                    buttonSize = 40.dp,
                    icon = { fgColor ->
                        FinalPageActionGlyphIcon(
                            glyph = primarySpec.glyph,
                            color = fgColor,
                            size = 16.dp,
                        )
                    },
                )
            } else {
                EInkButton(
                    text = favoriteSpec.label,
                    contentDescription = favoriteSpec.contentDescription,
                    onClick = onToggleFavorite,
                    filled = favoriteSpec.filled,
                    minHeight = 40.dp,
                    contentPadding = actionButtonPadding,
                    textStyle = actionButtonTextStyle,
                    leadingIcon = { fgColor ->
                        HeartGlyph(
                            filled = favoriteSpec.heartFilled,
                            color = fgColor,
                            modifier = Modifier.size(14.dp),
                        )
                    },
                    modifier = Modifier.weight(1f),
                )
                EInkButton(
                    text = primarySpec.label,
                    contentDescription = primarySpec.contentDescription,
                    onClick = primaryOnClick,
                    filled = false,
                    minHeight = 40.dp,
                    contentPadding = actionButtonPadding,
                    textStyle = actionButtonTextStyle,
                    leadingIcon = { fgColor ->
                        FinalPageActionGlyphIcon(
                            glyph = primarySpec.glyph,
                            color = fgColor,
                            size = 14.dp,
                        )
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
