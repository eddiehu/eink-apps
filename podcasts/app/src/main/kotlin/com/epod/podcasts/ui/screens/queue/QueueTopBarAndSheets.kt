package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkBottomTabBar
import com.epod.eink.ui.components.EInkBottomTabItem
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkFloatingNavPill
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.SettingsGearGlyph
import com.epod.eink.ui.components.SlidersGlyph
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.data.db.PodcastsLayoutMode
import com.epod.podcasts.data.db.PodcastsSortOrder
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.ui.PodcastsHomeTab

@Composable
internal fun QueueScreenTopBar(
    selectedTab: PodcastsHomeTab,
    subscribedPodcastsCount: Int,
    upNextCount: Int,
    nonEInkMode: Boolean,
    activeListNotEmpty: Boolean,
    activeSafePage: Int,
    activeTotalPages: Int,
    topBarHorizPadDp: Dp,
    onOpenSortSheet: () -> Unit,
    onResetActivePageToFirst: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val colors = EInkTheme.colors
    val headerText = when (selectedTab) {
        PodcastsHomeTab.PODCASTS -> "Podcasts ($subscribedPodcastsCount)"
        PodcastsHomeTab.FEED -> "Feed"
        PodcastsHomeTab.UP_NEXT -> "Up Next ($upNextCount)"
    }
    EInkTopBar(
        horizontalPadding = topBarHorizPadDp,
        leftContent = {
            BasicText(
                text = headerText,
                style = EInkTypography.headerTitle.copy(
                    color = colors.ink,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 2.dp),
            )
        },
        rightContent = {
            if (selectedTab == PodcastsHomeTab.PODCASTS) {
                EInkIconButton(
                    contentDescription = "Podcasts View & Sort",
                    onClick = onOpenSortSheet,
                    buttonSize = 32.dp,
                    modifier = Modifier.size(32.dp),
                ) { fgColor ->
                    SlidersGlyph(
                        color = fgColor,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
            if (!nonEInkMode && activeListNotEmpty && activeTotalPages > 1) {
                val isFeedTab = selectedTab == PodcastsHomeTab.FEED
                val pageText = if (isFeedTab) {
                    "Page ${activeSafePage + 1}"
                } else {
                    "${activeSafePage + 1} / $activeTotalPages"
                }
                val pageContentDesc = if (isFeedTab) {
                    if (activeSafePage > 0) {
                        "Page ${activeSafePage + 1}, tap to return to page 1"
                    } else {
                        "Page 1"
                    }
                } else {
                    if (activeSafePage > 0) {
                        "Page ${activeSafePage + 1} of $activeTotalPages, tap to return to page 1"
                    } else {
                        "Page 1 of $activeTotalPages"
                    }
                }
                EInkButton(
                    text = pageText,
                    onClick = onResetActivePageToFirst,
                    minHeight = 32.dp,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    contentDescription = pageContentDesc,
                    textStyle = EInkTypography.caption.copy(
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum",
                    ),
                )
            }
            EInkIconButton(
                contentDescription = "Settings",
                onClick = onOpenSettings,
                buttonSize = 32.dp,
                modifier = Modifier.size(32.dp),
            ) { fgColor ->
                SettingsGearGlyph(
                    color = fgColor,
                    modifier = Modifier.size(17.dp),
                )
            }
        },
    )
}

@Composable
internal fun QueueSideBySideBottomPills(
    tabs: List<EInkBottomTabItem<PodcastsHomeTab>>,
    selectedTab: PodcastsHomeTab,
    nowPlaying: QueuedEpisodeEntity,
    nowPlayingTitle: String,
    nowPlayingPodcastTitle: String,
    artworkBitmap: Bitmap?,
    playbackPositionMs: Long,
    playbackDurationMs: Long,
    isPlaying: Boolean,
    expandedMiniPlayerBar: Boolean,
    rowHorizPadDp: Dp,
    inlineActionState: EInkInlineActionState,
    pinnedBarModifier: Modifier,
    onSelectTab: (PodcastsHomeTab) -> Unit,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
) {
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .padding(horizontal = rowHorizPadDp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EInkFloatingNavPill(
                tabs = tabs,
                selectedKey = selectedTab,
                onSelectTab = { tab ->
                    inlineActionState.dismiss()
                    onSelectTab(tab)
                },
            )
            PinnedNowPlayingBar(
                episodeTitle = nowPlayingTitle.ifBlank { nowPlaying.title },
                podcastTitle = nowPlayingPodcastTitle.ifBlank { nowPlaying.podcastTitle },
                artworkBitmap = artworkBitmap,
                playbackPositionMs = playbackPositionMs,
                playbackDurationMs = playbackDurationMs,
                isPlaying = isPlaying,
                expanded = expandedMiniPlayerBar,
                horizontalPadding = rowHorizPadDp,
                onOpenNowPlaying = onOpenNowPlaying,
                onTogglePlayPause = onTogglePlayPause,
                compactPillSideBySide = true,
                modifier = Modifier
                    .weight(1f)
                    .then(pinnedBarModifier),
            )
        }
    }
}

@Composable
internal fun QueueBottomDockedChrome(
    useFloatingNavPill: Boolean,
    floatingPinnedBar: Boolean,
    nowPlaying: QueuedEpisodeEntity?,
    tabs: List<EInkBottomTabItem<PodcastsHomeTab>>,
    selectedTab: PodcastsHomeTab,
    nowPlayingTitle: String,
    nowPlayingPodcastTitle: String,
    artworkBitmap: Bitmap?,
    playbackPositionMs: Long,
    playbackDurationMs: Long,
    isPlaying: Boolean,
    expandedMiniPlayerBar: Boolean,
    rowHorizPadDp: Dp,
    viewportWidth: Dp,
    inlineActionState: EInkInlineActionState,
    pinnedBarModifier: Modifier,
    onSelectTab: (PodcastsHomeTab) -> Unit,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
) {
    if (!useFloatingNavPill && !floatingPinnedBar && nowPlaying != null) {
        PinnedNowPlayingBar(
            episodeTitle = nowPlayingTitle.ifBlank { nowPlaying.title },
            podcastTitle = nowPlayingPodcastTitle.ifBlank { nowPlaying.podcastTitle },
            artworkBitmap = artworkBitmap,
            playbackPositionMs = playbackPositionMs,
            playbackDurationMs = playbackDurationMs,
            isPlaying = isPlaying,
            expanded = expandedMiniPlayerBar,
            horizontalPadding = rowHorizPadDp,
            onOpenNowPlaying = onOpenNowPlaying,
            onTogglePlayPause = onTogglePlayPause,
            modifier = pinnedBarModifier,
        )
    }

    if (!useFloatingNavPill) {
        EInkBottomTabBar(
            tabs = tabs,
            selectedKey = selectedTab,
            onSelectTab = { tab ->
                inlineActionState.dismiss()
                onSelectTab(tab)
            },
            viewportWidthDp = viewportWidth,
        )
    }
}

@Composable
internal fun QueueSortBottomSheetHost(
    visible: Boolean,
    sortOrder: PodcastsSortOrder,
    layoutMode: PodcastsLayoutMode,
    showTitles: Boolean,
    onSelectSortOrder: (PodcastsSortOrder) -> Unit,
    onSelectLayoutMode: (PodcastsLayoutMode) -> Unit,
    onSetShowTitles: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    EInkAnimatedBottomSheet(
        visible = visible,
        onDismiss = onDismiss,
    ) {
        PodcastsSortAndViewSheet(
            sortOrder = sortOrder,
            layoutMode = layoutMode,
            showTitles = showTitles,
            onSelectSortOrder = onSelectSortOrder,
            onSelectLayoutMode = onSelectLayoutMode,
            onSetShowTitles = onSetShowTitles,
            onDismiss = onDismiss,
            hostedInSheet = true,
        )
    }
}
