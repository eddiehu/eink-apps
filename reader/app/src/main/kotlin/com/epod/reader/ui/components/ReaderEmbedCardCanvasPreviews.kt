package com.epod.reader.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.engine.model.EmbedKind
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RenderedPage

@Preview(name = "Social Embed Card · Mudita Kompakt", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderSocialEmbedCardKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.FIT_SCREEN,
            onExitPreview = {},
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            val density = LocalDensity.current
            val formatting = ReaderFormatting()
            val paints = rememberReaderDrawPaints(
                inkArgb = EInkTheme.colors.ink.toArgb(),
                secondaryInkArgb = EInkTheme.colors.inkSecondary.toArgb(),
                accentArgb = EInkTheme.colors.accent.toArgb(),
                formatting = formatting,
            )
            val metrics = paints.embedMetrics
            val xPx = with(density) { 14.dp.roundToPx() }
            val cardW = with(density) { 292.dp.roundToPx() }
            val topMargin = with(density) { 16.dp.roundToPx() }
            val cardGap = with(density) { 16.dp.roundToPx() }
            val tweetBodyH = with(density) { 72.dp.roundToPx() }
            val tweetH = metrics.socialTextAreaHeightPx(tweetBodyH)
            val tweetBodyTopOffset = metrics.paddingPx + metrics.smallLinePx + metrics.bodyGapPx
            val tweetSlice = PageSlice.EmbedSlice(
                blockIndex = 0,
                xPx = xPx,
                yPx = topMargin,
                widthPx = cardW,
                heightPx = tweetH,
                kind = EmbedKind.TWITTER,
                url = "https://x.com/NBA/status/1857251200000000000",
                title = null,
                providerLabel = "X",
                displayUrl = "x.com/NBA/status/1857251200000000000",
                thumbnailLocalPath = null,
                thumbnailHeightPx = 0,
                titleMaxLines = 0,
                paddingPx = metrics.paddingPx,
                authorLabel = "@NBA",
                footerMeta = "Nov 14, 2024",
                bodyTopOffsetPx = tweetBodyTopOffset,
                bodyHeightPx = tweetBodyH,
                bodyPlainText = "Victor Wembanyama drops 40 points, 12 rebounds, and 4 blocks in San Antonio's win tonight.",
            )
            val ytThumbH = with(density) { 120.dp.roundToPx() }
            val ytH = ytThumbH + metrics.textAreaHeightPx(titleLines = 2)
            val ytSlice = PageSlice.EmbedSlice(
                blockIndex = 1,
                xPx = xPx,
                yPx = topMargin + tweetH + cardGap,
                widthPx = cardW,
                heightPx = ytH,
                kind = EmbedKind.YOUTUBE,
                url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                title = "Victor Wembanyama Full Game Highlights vs Lakers",
                providerLabel = "YouTube",
                displayUrl = "youtube.com/watch?v=dQw4w9WgXcQ",
                thumbnailLocalPath = null,
                thumbnailHeightPx = ytThumbH,
                titleMaxLines = 2,
                paddingPx = metrics.paddingPx,
            )
            val previewPage = RenderedPage(
                pageIndex = 0,
                items = listOf(tweetSlice, ytSlice),
                startCharOffset = 0,
                endCharOffset = 100,
                activeChapterTitle = null,
                isFinalPage = false,
                contentBottomPx = ytSlice.yPx + ytSlice.heightPx,
            )
            ReaderPageView(
                page = previewPage,
                trimTopPx = 0,
                nonEInkMode = false,
                shouldPlayAnimation = false,
                canOpenExternalUrls = true,
                paints = paints,
                peekInlineImageBitmap = { null },
                loadInlineImageBitmap = { null },
                loadAnimatedMediaFile = { _, _, _ -> null },
                modifier = Modifier
                    .fillMaxSize()
                    .background(EInkTheme.colors.background),
            )
        }
    }
}
