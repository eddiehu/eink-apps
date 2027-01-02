package com.epod.podcasts.ui

import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.storage.EInkAppearanceState
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.playback.PlaybackState
import java.util.Locale
import com.epod.podcasts.data.db.ChapterEntity
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.PodcastDetailData
import com.epod.podcasts.data.db.PodcastsLayoutMode
import com.epod.podcasts.data.db.PodcastsSortOrder
import com.epod.podcasts.data.db.QueueCandidate
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.db.SubscribedPodcastEntity
import com.epod.podcasts.data.db.parsePublishedEpochMs
import com.epod.podcasts.data.media.ParsedShowNotes
import com.epod.podcasts.data.media.StorageStats

enum class PodcastsHomeTab(val label: String) {
    PODCASTS("Podcasts"),
    FEED("Feed"),
    UP_NEXT("Up Next"),
}

enum class NowPlayingTopBarMode {
    Default,
    SpeedStrip,
    ConfirmMarkPlayed,
}

sealed interface BrowseRoute : AppRoute

sealed interface AppRoute {
    data object Login : AppRoute
    data class Chapters(val episodeUuid: String) : AppRoute
    data object NowPlaying : AppRoute
    data class Description(val episodeUuid: String) : AppRoute
    data object Queue : BrowseRoute

    data class PodcastDetail(
        val podcastUuid: String,
    ) : BrowseRoute

    data class EpisodeDetail(
        val episodeUuid: String,
        val podcastUuid: String,
    ) : BrowseRoute

    data class Settings(
        val returnTo: AppRoute = AppRoute.Queue,
    ) : AppRoute

    data class AppearanceSettings(
        val returnTo: AppRoute = AppRoute.Queue,
    ) : AppRoute

    data class UiFontPicker(
        val returnTo: AppRoute = AppRoute.Queue,
    ) : AppRoute

    data class DevSettings(
        val returnTo: AppRoute = AppRoute.Queue,
    ) : AppRoute
}

internal fun sanitizePodcastsReturnRoute(route: AppRoute): AppRoute =
    if (route is AppRoute.Settings ||
        route is AppRoute.AppearanceSettings ||
        route is AppRoute.UiFontPicker ||
        route is AppRoute.DevSettings ||
        route == AppRoute.Login
    ) {
        AppRoute.Queue
    } else {
        route
    }

internal fun resolvePodcastsPushParent(route: AppRoute): AppRoute? = when (route) {
    is AppRoute.Settings -> sanitizePodcastsReturnRoute(route.returnTo)
    is AppRoute.AppearanceSettings -> AppRoute.Settings(returnTo = sanitizePodcastsReturnRoute(route.returnTo))
    is AppRoute.UiFontPicker -> AppRoute.Settings(returnTo = sanitizePodcastsReturnRoute(route.returnTo))
    is AppRoute.DevSettings -> AppRoute.Settings(returnTo = sanitizePodcastsReturnRoute(route.returnTo))
    is AppRoute.PodcastDetail -> AppRoute.Queue
    is AppRoute.EpisodeDetail -> if (route.podcastUuid.isNotBlank()) {
        AppRoute.PodcastDetail(route.podcastUuid)
    } else {
        AppRoute.Queue
    }
    AppRoute.Login,
    AppRoute.Queue,
    AppRoute.NowPlaying,
    is AppRoute.Chapters,
    is AppRoute.Description -> null
}

internal fun isPodcastsRootRoute(route: AppRoute): Boolean = when (route) {
    AppRoute.Login,
    AppRoute.Queue,
    AppRoute.NowPlaying,
    is AppRoute.Chapters,
    is AppRoute.Description -> true
    is AppRoute.PodcastDetail,
    is AppRoute.EpisodeDetail,
    is AppRoute.Settings,
    is AppRoute.AppearanceSettings,
    is AppRoute.UiFontPicker,
    is AppRoute.DevSettings -> false
}

internal fun stripLeadingThe(title: String): String {
    val trimmed = title.trim()
    return if (trimmed.length > 4 && trimmed.startsWith("the ", ignoreCase = true)) {
        trimmed.substring(4).trimStart()
    } else {
        trimmed
    }
}

internal fun sortSubscribedPodcasts(
    podcasts: List<SubscribedPodcastEntity>,
    sortOrder: PodcastsSortOrder,
    latestEpisodeEpochByPodcast: Map<String, Long>,
): List<SubscribedPodcastEntity> {
    if (podcasts.size <= 1) return podcasts
    val alphabeticalComparator = compareBy<SubscribedPodcastEntity>(
        { stripLeadingThe(it.title).lowercase(Locale.US) },
        { it.title.lowercase(Locale.US) },
        { it.uuid },
    )
    if (sortOrder == PodcastsSortOrder.ALPHABETICAL) {
        return podcasts.sortedWith(alphabeticalComparator)
    }
    return podcasts.sortedWith(
        compareByDescending<SubscribedPodcastEntity> { latestEpisodeEpochByPodcast[it.uuid] ?: 0L }
            .thenComparing(alphabeticalComparator),
    )
}

internal fun sortSubscribedPodcasts(
    podcasts: List<SubscribedPodcastEntity>,
    sortOrder: PodcastsSortOrder,
    feedEpisodes: List<FeedEpisodeEntity>,
    queue: List<QueuedEpisodeEntity>,
    cachedDetailLatestEpochByPodcast: Map<String, Long>,
): List<SubscribedPodcastEntity> {
    if (podcasts.size <= 1 || sortOrder == PodcastsSortOrder.ALPHABETICAL) {
        return sortSubscribedPodcasts(podcasts, sortOrder, emptyMap())
    }
    val latestByPodcast = HashMap<String, Long>(podcasts.size * 2)
    for (ep in feedEpisodes) {
        if (ep.podcastUuid.isNotBlank() && ep.publishedEpochMs > 0L) {
            val prev = latestByPodcast[ep.podcastUuid] ?: 0L
            if (ep.publishedEpochMs > prev) latestByPodcast[ep.podcastUuid] = ep.publishedEpochMs
        }
    }
    for (ep in queue) {
        if (ep.podcastUuid.isNotBlank() && ep.publishedIso.isNotBlank()) {
            val epochMs = parsePublishedEpochMs(ep.publishedIso)
            if (epochMs > 0L) {
                val prev = latestByPodcast[ep.podcastUuid] ?: 0L
                if (epochMs > prev) latestByPodcast[ep.podcastUuid] = epochMs
            }
        }
    }
    for ((podUuid, epochMs) in cachedDetailLatestEpochByPodcast) {
        if (podUuid.isNotBlank() && epochMs > 0L) {
            val prev = latestByPodcast[podUuid] ?: 0L
            if (epochMs > prev) latestByPodcast[podUuid] = epochMs
        }
    }
    return sortSubscribedPodcasts(podcasts, sortOrder, latestByPodcast)
}

data class LoginUiState(
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
)

data class NotesChaptersUiState(
    val episodeUuid: String? = null,
    val podcastTitle: String = "",
    val episodeTitle: String = "",
    val isLoading: Boolean = false,
    val hasTransientFailure: Boolean = false,
    val showNotes: ParsedShowNotes = ParsedShowNotes("", emptyList()),
    val chapters: List<ChapterEntity> = emptyList(),
)

data class PodcastDetailUiState(
    val podcastUuid: String? = null,
    val detail: PodcastDetailData? = null,
    val isLoading: Boolean = false,
    val isResolvingInitialDetail: Boolean = false,
    val errorMessage: String? = null,
    val newestFirst: Boolean = true,
)

data class EpisodeDetailUiState(
    val episodeUuid: String? = null,
    val podcastUuid: String = "",
    val podcastTitle: String = "",
    val episodeTitle: String = "",
    val publishedIso: String = "",
    val publishedEpochMs: Long = 0L,
    val durationSec: Long = 0L,
    val playedUpToMs: Long = 0L,
    val playingStatus: Int = EpisodePlayingStatus.NOT_PLAYED.code,
    val enclosureUrl: String = "",
    val artworkUrl: String? = null,
    val isQueued: Boolean = false,
    val isActiveEpisode: Boolean = false,
    val isPlaying: Boolean = false,
    val isLoadingNotes: Boolean = false,
    val hasNotesTransientFailure: Boolean = false,
    val showNotes: ParsedShowNotes = ParsedShowNotes("", emptyList()),
    val chapters: List<ChapterEntity> = emptyList(),
) {
    fun toQueueCandidate(): QueueCandidate = QueueCandidate(
        uuid = episodeUuid.orEmpty(),
        podcastUuid = podcastUuid,
        podcastTitle = podcastTitle,
        title = episodeTitle,
        enclosureUrl = enclosureUrl,
        publishedIso = publishedIso,
        durationSec = durationSec,
        playedUpToMs = playedUpToMs,
        playingStatus = playingStatus,
        artworkUrl = artworkUrl,
    )
}

data class PodcastsUiState(
    val isLoggedIn: Boolean = false,
    val session: AuthSession? = null,
    val route: AppRoute = AppRoute.Login,
    val browseStack: List<BrowseRoute> = listOf(AppRoute.Queue),
    val nightModeSetting: NightModeSetting = NightModeSetting.AUTO,
    val darkAppIcon: Boolean = false,
    val launcherIconStyle: LauncherIconStyle = LauncherIconStyle.WHITE,
    val nonEInkMode: Boolean = false,
    val lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    val darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    val uiFontSelection: EInkFontSelection = EInkFontSelection(),
    val uiFontScalePercent: Int = EInkUiFontScale.DEFAULT_PERCENT,
    val userFonts: List<EInkFontFamily> = emptyList(),
    val customFontGeneration: Long = 0L,
    val customFontFolderName: String? = null,
    val isScanningCustomFonts: Boolean = false,
    val wifiOnlyDownloads: Boolean = true,
    val playbackSpeed: Float = 1.0f,
    val kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
    val muditaKompaktMode: Boolean = false,
    val muditaDisplayMode: MuditaDisplayMode = MuditaDisplayMode.DEFAULT,
    val artworkVersion: Long = 0L,
    val queue: List<QueuedEpisodeEntity> = emptyList(),
    val feedEpisodes: List<FeedEpisodeEntity> = emptyList(),
    val subscribedPodcasts: List<SubscribedPodcastEntity> = emptyList(),
    val isSubscribedPodcastsSyncing: Boolean = false,
    val podcastsLayoutMode: PodcastsLayoutMode = PodcastsLayoutMode.GRID_3,
    val podcastsSortOrder: PodcastsSortOrder = PodcastsSortOrder.ALPHABETICAL,
    val podcastsShowTitles: Boolean = true,
    val selectedHomeTab: PodcastsHomeTab = PodcastsHomeTab.UP_NEXT,
    val isFeedLoading: Boolean = false,
    val isFeedLoadingMore: Boolean = false,
    val canLoadMoreFeed: Boolean = false,
    val feedBackfillError: String? = null,
    val nowPlayingEpisode: QueuedEpisodeEntity? = null,
    val playbackState: PlaybackState = PlaybackState(),
    val topBarMode: NowPlayingTopBarMode = NowPlayingTopBarMode.Default,
    val isSyncing: Boolean = false,
    val storageStats: StorageStats = StorageStats(0, 0L),
    val loginState: LoginUiState = LoginUiState(),
    val notesState: NotesChaptersUiState = NotesChaptersUiState(),
    val podcastDetailState: PodcastDetailUiState = PodcastDetailUiState(),
    val episodeDetailState: EpisodeDetailUiState = EpisodeDetailUiState(),
) {
    val appearanceState: EInkAppearanceState
        get() = EInkAppearanceState(
            nightModeSetting = nightModeSetting,
            darkAppIcon = darkAppIcon,
            launcherIconStyle = launcherIconStyle,
            nonEInkMode = nonEInkMode,
            lightColorTheme = lightColorTheme,
            darkColorTheme = darkColorTheme,
            uiFontSelection = uiFontSelection,
            uiFontScalePercent = uiFontScalePercent,
            wifiOnlyDownloads = wifiOnlyDownloads,
            kompaktPreviewMode = kompaktPreviewMode,
            muditaDisplayMode = muditaDisplayMode,
            muditaKompaktMode = muditaKompaktMode,
        )
}

internal data class MediaSnapshot(
    val queue: List<QueuedEpisodeEntity>,
    val feedEpisodes: List<FeedEpisodeEntity>,
    val nowPlaying: QueuedEpisodeEntity?,
    val playbackState: PlaybackState,
    val storageStats: StorageStats,
)

internal data class DetailSnapshot(
    val podcastDetail: PodcastDetailUiState,
    val episodeDetail: EpisodeDetailUiState,
)
