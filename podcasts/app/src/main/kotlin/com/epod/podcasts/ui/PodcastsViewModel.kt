package com.epod.podcasts.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.NetworkMonitor
import com.epod.eink.ui.font.CustomFontState
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.podcasts.AppContainer
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PodcastEpisodesSortOrder
import com.epod.podcasts.data.AppPreferences
import com.epod.podcasts.data.ChapterEntity
import com.epod.podcasts.data.ChapterExtractor
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.EpisodeDownloadController
import com.epod.podcasts.data.EpisodeNotesTarget
import com.epod.podcasts.data.FeedEpisodeEntity
import com.epod.podcasts.data.ParsedShowNotes
import com.epod.podcasts.data.PodcastDetailData
import com.epod.podcasts.data.PodcastDetailEpisode
import com.epod.podcasts.data.PodcastsLayoutMode
import com.epod.podcasts.data.PodcastsSortOrder
import com.epod.podcasts.data.QueueCandidate
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.StorageStats
import com.epod.podcasts.data.SubscribedPodcastEntity
import com.epod.podcasts.data.SyncCoordinator
import com.epod.podcasts.data.SyncStatus
import com.epod.podcasts.data.parsePublishedEpochMs
import com.epod.podcasts.data.toQueueCandidate
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.playback.PlayerController
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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
)

class PodcastsViewModel(
    private val authStore: AuthStore,
    private val appPreferences: AppPreferences,
    private val syncCoordinator: SyncCoordinator,
    private val downloadController: EpisodeDownloadController,
    private val chapterExtractor: ChapterExtractor,
    private val playerController: PlayerController,
    private val cachedArtworkLookup: (podcastUuid: String) -> Bitmap? = { null },
    private val artworkLoader: suspend (podcastUuid: String, fallbackUrl: String?) -> Bitmap? = { _, _ -> null },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val customFontStore: CustomFontStore? = null,
    private val networkMonitor: NetworkMonitor? = null,
    private val cachedThumbnailLookup: (podcastUuid: String) -> Bitmap? = { null },
    private val thumbnailLoader: suspend (podcastUuid: String, fallbackUrl: String?) -> Bitmap? = { _, _ -> null },
    private val artworkVersionFlow: StateFlow<Long> = MutableStateFlow(0L),
    private val artworkRevalidator: suspend (podcastUuid: String, fallbackUrl: String?, force: Boolean) -> Boolean = { _, _, _ -> false },
) : ViewModel() {

    private val _browseStack = MutableStateFlow<List<BrowseRoute>>(listOf(AppRoute.Queue))
    private val _overlayRoute = MutableStateFlow<AppRoute?>(
        if (authStore.isLoggedIn && syncCoordinator.queueFlow.value.isNotEmpty()) {
            AppRoute.NowPlaying
        } else {
            null
        },
    )
    private var hasUserNavigated = false

    private val _selectedHomeTab = MutableStateFlow(PodcastsHomeTab.UP_NEXT)
    private val _actionToastEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val actionToastEvents: SharedFlow<String> = _actionToastEvents.asSharedFlow()

    private val _topBarMode = MutableStateFlow(NowPlayingTopBarMode.Default)
    private var lastObservedEpisodeUuid: String? =
        playerController.playbackStateFlow.value.episodeUuid ?: syncCoordinator.nowPlayingFlow.value?.uuid
    private var lastObservedSessionUuid: String? =
        authStore.currentSession?.uuid?.takeIf { it.isNotBlank() }

    private val _loginState = MutableStateFlow(LoginUiState())
    private val _notesState = MutableStateFlow(NotesChaptersUiState())
    private val _podcastDetailState = MutableStateFlow(PodcastDetailUiState())
    private val _detailCacheNonce = MutableStateFlow(0L)
    private val podcastSortNewestFirstByUuid = mutableMapOf<String, Boolean>()

    private data class EpisodeDetailTarget(
        val candidate: QueueCandidate,
        val publishedEpochMs: Long,
    )

    private data class EpisodeDetailNotesState(
        val episodeUuid: String? = null,
        val isLoading: Boolean = false,
        val hasTransientFailure: Boolean = false,
        val showNotes: ParsedShowNotes = ParsedShowNotes("", emptyList()),
        val chapters: List<ChapterEntity> = emptyList(),
    )

    private val _episodeDetailTarget = MutableStateFlow<EpisodeDetailTarget?>(null)
    private val _episodeDetailNotes = MutableStateFlow(EpisodeDetailNotesState())

    private var chaptersObserverJob: Job? = null
    private var notesLoadJob: Job? = null
    private var podcastDetailLoadJob: Job? = null
    private var episodeDetailChaptersJob: Job? = null
    private var episodeDetailNotesJob: Job? = null
    private var artworkLoadJob: Job? = null
    private var artworkRevalidateJob: Job? = null
    private var lastRevalidatedNowPlayingPodcastUuid: String? = null

    private val initialPodcastUuid: String =
        playerController.playbackStateFlow.value.podcastUuid
            .ifBlank { syncCoordinator.nowPlayingFlow.value?.podcastUuid.orEmpty() }
    private val initialArtworkBitmap: Bitmap? =
        if (initialPodcastUuid.isNotBlank()) cachedArtworkLookup(initialPodcastUuid) else null

    private val _artworkBitmap = MutableStateFlow<Pair<String, Bitmap?>>(
        initialPodcastUuid to initialArtworkBitmap,
    )
    val artworkBitmapFlow: StateFlow<Bitmap?> = _artworkBitmap
        .map { it.second }
        .stateIn(viewModelScope, SharingStarted.Eagerly, initialArtworkBitmap)

    private data class ArtworkLoadKey(
        val podcastUuid: String,
        val fallbackArtUrl: String?,
        val nonEInkMode: Boolean,
        val retryNonce: Long,
    )

    private val _artworkRetryNonce = MutableStateFlow(0L)
    private var loadedArtworkPodcastUuid: String? =
        if (initialArtworkBitmap != null) initialPodcastUuid else null
    private var loadedArtworkColorMode: Boolean = appPreferences.nonEInkModeFlow.value
    private var inFlightArtworkKey: ArtworkLoadKey? = null

    private data class CoreSnapshot(
        val session: AuthSession?,
        val nightModeSetting: NightModeSetting,
        val wifiOnly: Boolean,
        val playbackSpeed: Float,
        val darkAppIcon: Boolean,
        val launcherIconStyle: LauncherIconStyle = LauncherIconStyle.WHITE,
        val nonEInkMode: Boolean = false,
        val lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
        val darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    )

    private data class MediaSnapshot(
        val queue: List<QueuedEpisodeEntity>,
        val feedEpisodes: List<FeedEpisodeEntity>,
        val nowPlaying: QueuedEpisodeEntity?,
        val playbackState: PlaybackState,
        val storageStats: StorageStats,
    )

    private data class PodcastsLibrarySnapshot(
        val subscribedPodcasts: List<SubscribedPodcastEntity>,
        val isSubscribedPodcastsSyncing: Boolean,
        val layoutMode: PodcastsLayoutMode,
        val sortOrder: PodcastsSortOrder,
        val showTitles: Boolean,
    )

    private data class LocalUiSnapshot(
        val browseStack: List<BrowseRoute>,
        val overlayRoute: AppRoute?,
        val selectedHomeTab: PodcastsHomeTab,
        val topBarMode: NowPlayingTopBarMode,
        val loginState: LoginUiState,
        val notesState: NotesChaptersUiState,
    )

    private data class DetailSnapshot(
        val podcastDetail: PodcastDetailUiState,
        val episodeDetail: EpisodeDetailUiState,
    )

    private data class EpisodeDetailRawMedia(
        val queue: List<QueuedEpisodeEntity>,
        val nowPlaying: QueuedEpisodeEntity?,
        val feed: List<FeedEpisodeEntity>,
        val playbackState: PlaybackState,
        val podcastDetail: PodcastDetailUiState,
    )

    private data class ActiveMediaKey(
        val activeUuid: String?,
        val podcastUuid: String,
        val fallbackArtUrl: String?,
        val isLoggedIn: Boolean,
        val sessionUuid: String?,
        val nonEInkMode: Boolean,
        val retryNonce: Long,
    )

    private data class PodcastDetailOverlayTrigger(
        val activePodcastUuid: String,
        val activeHeadUuid: String?,
        val queueProjection: List<Triple<String, Int, Long>>,
        val feedProjection: List<Triple<String, Int, Long>>,
        val detailMutationVersion: Long,
    )

    private val coreFlow = combine(
        combine(
            authStore.sessionFlow,
            appPreferences.nightModeSettingFlow,
            appPreferences.wifiOnlyDownloadsFlow,
            appPreferences.playbackSpeedFlow,
            appPreferences.darkAppIconFlow,
        ) { session, nightModeSetting, wifiOnly, speed, darkAppIcon ->
            CoreSnapshot(session, nightModeSetting, wifiOnly, speed, darkAppIcon)
        },
        appPreferences.launcherIconStyleFlow,
        appPreferences.nonEInkModeFlow,
        appPreferences.lightColorThemeFlow,
        appPreferences.darkColorThemeFlow,
    ) { core, launcherIconStyle, nonEInkMode, lightColorTheme, darkColorTheme ->
        core.copy(
            launcherIconStyle = launcherIconStyle,
            nonEInkMode = nonEInkMode,
            lightColorTheme = lightColorTheme,
            darkColorTheme = darkColorTheme,
        )
    }.distinctUntilChanged()

    private val mergedFeedFlow = combine(
        syncCoordinator.feedFlow,
        syncCoordinator.feedBackfillStateFlow,
    ) { roomFeed, backfill ->
        SyncCoordinator.mergeFeedWithBackfill(roomFeed, backfill.revealedEpisodes)
    }.distinctUntilChanged().flowOn(defaultDispatcher)

    private val mediaFlow = combine(
        syncCoordinator.queueFlow,
        syncCoordinator.nowPlayingFlow,
        mergedFeedFlow,
        playerController.playbackStateFlow,
        downloadController.storageStatsFlow,
    ) { queue, nowPlaying, feedEpisodes, playbackState, storageStats ->
        // Strip transient download/checkpoint fields from nowPlayingEpisode and index-0 checkpoint
        // timestamps from queue/feedEpisodes so 15s SQLite progress ticks and index-0 downloads never cause spurious recompositions.
        MediaSnapshot(
            queue = normalizeQueueForUi(queue),
            feedEpisodes = normalizeFeedForUi(feedEpisodes, nowPlaying?.uuid),
            nowPlaying = normalizeNowPlayingForUi(nowPlaying),
            playbackState = playbackState,
            storageStats = storageStats,
        )
    }.distinctUntilChanged().flowOn(defaultDispatcher)

    private val feedLatestEpochByPodcastFlow = mergedFeedFlow
        .map { feed ->
            val map = HashMap<String, Long>(feed.size.coerceAtLeast(8))
            for (ep in feed) {
                if (ep.podcastUuid.isNotBlank() && ep.publishedEpochMs > 0L) {
                    val prev = map[ep.podcastUuid] ?: 0L
                    if (ep.publishedEpochMs > prev) map[ep.podcastUuid] = ep.publishedEpochMs
                }
            }
            map as Map<String, Long>
        }
        .distinctUntilChanged()

    private val queueLatestEpochByPodcastFlow = syncCoordinator.queueFlow
        .map { queue ->
            queue.mapNotNull { ep ->
                if (ep.podcastUuid.isNotBlank() && ep.publishedIso.isNotBlank()) {
                    ep.podcastUuid to ep.publishedIso
                } else {
                    null
                }
            }
        }
        .distinctUntilChanged()
        .map { pairs ->
            val map = HashMap<String, Long>(pairs.size.coerceAtLeast(8))
            for ((podUuid, publishedIso) in pairs) {
                val epochMs = parsePublishedEpochMs(publishedIso)
                if (epochMs > 0L) {
                    val prev = map[podUuid] ?: 0L
                    if (epochMs > prev) map[podUuid] = epochMs
                }
            }
            map as Map<String, Long>
        }
        .distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val sortedSubscribedPodcastsFlow = appPreferences.podcastsSortOrderFlow
        .flatMapLatest { sortOrder ->
            when (sortOrder) {
                PodcastsSortOrder.ALPHABETICAL -> syncCoordinator.subscribedPodcastsFlow.map { podcasts ->
                    sortSubscribedPodcasts(
                        podcasts = podcasts,
                        sortOrder = PodcastsSortOrder.ALPHABETICAL,
                        latestEpisodeEpochByPodcast = emptyMap(),
                    )
                }
                PodcastsSortOrder.RECENTLY_UPDATED -> combine(
                    syncCoordinator.subscribedPodcastsFlow,
                    feedLatestEpochByPodcastFlow,
                    queueLatestEpochByPodcastFlow,
                    _detailCacheNonce.map { syncCoordinator.latestCachedEpisodeEpochMsByPodcast() }.distinctUntilChanged(),
                ) { podcasts, feedLatest, queueLatest, detailLatest ->
                    val merged = HashMap<String, Long>((podcasts.size * 2).coerceAtLeast(16))
                    for ((k, v) in feedLatest) merged[k] = v
                    for ((k, v) in queueLatest) {
                        val prev = merged[k] ?: 0L
                        if (v > prev) merged[k] = v
                    }
                    for ((k, v) in detailLatest) {
                        val prev = merged[k] ?: 0L
                        if (v > prev) merged[k] = v
                    }
                    sortSubscribedPodcasts(
                        podcasts = podcasts,
                        sortOrder = PodcastsSortOrder.RECENTLY_UPDATED,
                        latestEpisodeEpochByPodcast = merged,
                    )
                }
            }
        }
        .distinctUntilChanged()
        .flowOn(defaultDispatcher)

    private val podcastsLibraryFlow = combine(
        sortedSubscribedPodcastsFlow,
        syncCoordinator.isSubscribedPodcastsSyncingFlow,
        appPreferences.podcastsLayoutModeFlow,
        appPreferences.podcastsSortOrderFlow,
        appPreferences.podcastsShowTitlesFlow,
    ) { sorted, isSyncing, layoutMode, sortOrder, showTitles ->
        PodcastsLibrarySnapshot(sorted, isSyncing, layoutMode, sortOrder, showTitles)
    }.distinctUntilChanged()

    private val episodeDetailMediaFlow = combine(
        syncCoordinator.queueFlow,
        syncCoordinator.nowPlayingFlow,
        mergedFeedFlow,
        playerController.playbackStateFlow,
        _podcastDetailState,
    ) { queue, nowPlaying, feed, playbackState, podcastDetail ->
        EpisodeDetailRawMedia(queue, nowPlaying, feed, playbackState, podcastDetail)
    }

    private val episodeDetailFlow = combine(
        _episodeDetailTarget,
        _episodeDetailNotes,
        episodeDetailMediaFlow,
    ) { target, notes, media ->
        resolveEpisodeDetailUiState(target, notes, media)
    }.distinctUntilChanged().flowOn(defaultDispatcher)

    private val detailFlow = combine(
        _podcastDetailState,
        episodeDetailFlow,
    ) { podcastDetail, episodeDetail ->
        DetailSnapshot(podcastDetail, episodeDetail)
    }.distinctUntilChanged()

    private val localUiFlow = combine(
        combine(_browseStack, _overlayRoute) { stack, overlay -> stack to overlay },
        _selectedHomeTab,
        _topBarMode,
        _loginState,
        _notesState,
    ) { (stack, overlay), selectedHomeTab, topBarMode, loginState, notesState ->
        LocalUiSnapshot(stack, overlay, selectedHomeTab, topBarMode, loginState, notesState)
    }.distinctUntilChanged()

    private val customFontStateFlow: StateFlow<CustomFontState> =
        customFontStore?.state ?: MutableStateFlow(CustomFontState())

    private data class SyncingFlags(
        val isSyncing: Boolean,
        val isFeedSyncing: Boolean,
        val isFeedLoadingMore: Boolean,
        val hasMoreFeedBackfill: Boolean,
        val feedBackfillError: String?,
    )

    private val syncingFlagsFlow = combine(
        syncCoordinator.syncStatusFlow.map { it is SyncStatus.Syncing }.distinctUntilChanged(),
        syncCoordinator.isFeedSyncingFlow,
        syncCoordinator.feedBackfillStateFlow.map {
            Triple(it.isLoading, it.hasMore, it.errorMessage)
        }.distinctUntilChanged(),
    ) { isSyncing, isFeedSyncing, (isLoadingMore, hasMore, errorMessage) ->
        SyncingFlags(
            isSyncing = isSyncing,
            isFeedSyncing = isFeedSyncing,
            isFeedLoadingMore = isLoadingMore,
            hasMoreFeedBackfill = hasMore,
            feedBackfillError = errorMessage,
        )
    }.distinctUntilChanged()

    private data class DisplayPrefsSnapshot(
        val kompaktPreviewMode: KompaktPreviewMode,
        val muditaDisplayMode: MuditaDisplayMode,
        val muditaKompaktMode: Boolean,
        val artworkVersion: Long,
    )

    private val displayPrefsFlow = combine(
        appPreferences.kompaktPreviewModeFlow,
        appPreferences.muditaDisplayModeFlow,
        appPreferences.muditaKompaktModeFlow,
        artworkVersionFlow,
    ) { kompaktPreviewMode, muditaDisplayMode, muditaKompaktMode, artworkVersion ->
        DisplayPrefsSnapshot(
            kompaktPreviewMode = kompaktPreviewMode,
            muditaDisplayMode = muditaDisplayMode,
            muditaKompaktMode = muditaKompaktMode,
            artworkVersion = artworkVersion,
        )
    }.distinctUntilChanged()

    private val initialBackfillState = syncCoordinator.feedBackfillStateFlow.value
    private val initialMergedFeed = SyncCoordinator.mergeFeedWithBackfill(
        syncCoordinator.feedFlow.value,
        initialBackfillState.revealedEpisodes,
    )
    private val initialNowPlaying = normalizeNowPlayingForUi(syncCoordinator.nowPlayingFlow.value)
    private val initialSubscribedPodcasts = sortSubscribedPodcasts(
        podcasts = syncCoordinator.subscribedPodcastsFlow.value,
        sortOrder = appPreferences.podcastsSortOrderFlow.value,
        feedEpisodes = initialMergedFeed,
        queue = syncCoordinator.queueFlow.value,
        cachedDetailLatestEpochByPodcast = syncCoordinator.latestCachedEpisodeEpochMsByPodcast(),
    )

    val uiState: StateFlow<PodcastsUiState> = combine(
        combine(
            coreFlow,
            mediaFlow,
            localUiFlow,
            displayPrefsFlow,
            podcastsLibraryFlow,
        ) { core, media, local, displayPrefs, library ->
            val isLoggedIn = core.session != null
            val effectiveRoute = computeEffectiveRoute(isLoggedIn, local.browseStack, local.overlayRoute)
            PodcastsUiState(
                isLoggedIn = isLoggedIn,
                session = core.session,
                route = effectiveRoute,
                browseStack = if (isLoggedIn) local.browseStack else listOf(AppRoute.Queue),
                nightModeSetting = core.nightModeSetting,
                darkAppIcon = core.darkAppIcon,
                launcherIconStyle = core.launcherIconStyle,
                nonEInkMode = core.nonEInkMode,
                lightColorTheme = core.lightColorTheme,
                darkColorTheme = core.darkColorTheme,
                wifiOnlyDownloads = core.wifiOnly,
                playbackSpeed = core.playbackSpeed,
                kompaktPreviewMode = displayPrefs.kompaktPreviewMode,
                muditaKompaktMode = displayPrefs.muditaKompaktMode,
                muditaDisplayMode = displayPrefs.muditaDisplayMode,
                artworkVersion = displayPrefs.artworkVersion,
                queue = media.queue,
                feedEpisodes = media.feedEpisodes,
                subscribedPodcasts = library.subscribedPodcasts,
                isSubscribedPodcastsSyncing = library.isSubscribedPodcastsSyncing,
                podcastsLayoutMode = library.layoutMode,
                podcastsSortOrder = library.sortOrder,
                podcastsShowTitles = library.showTitles,
                selectedHomeTab = local.selectedHomeTab,
                nowPlayingEpisode = media.nowPlaying,
                playbackState = media.playbackState,
                topBarMode = local.topBarMode,
                storageStats = media.storageStats,
                loginState = local.loginState,
                notesState = local.notesState,
            )
        },
        appPreferences.uiFontSelectionFlow,
        appPreferences.uiFontScalePercentFlow,
        customFontStateFlow,
        syncingFlagsFlow,
        detailFlow,
    ) { args ->
        val base = args[0] as PodcastsUiState
        val uiFontSelection = args[1] as EInkFontSelection
        val uiFontScalePercent = args[2] as Int
        val customFontState = args[3] as CustomFontState
        val syncingFlags = args[4] as SyncingFlags
        val detail = args[5] as DetailSnapshot
        base.copy(
            uiFontSelection = uiFontSelection,
            uiFontScalePercent = uiFontScalePercent,
            userFonts = customFontState.userFonts,
            customFontGeneration = customFontState.generation,
            customFontFolderName = customFontState.folderName,
            isScanningCustomFonts = customFontState.isScanning,
            isSyncing = syncingFlags.isSyncing,
            isFeedLoading = syncingFlags.isFeedSyncing,
            isFeedLoadingMore = syncingFlags.isFeedLoadingMore,
            canLoadMoreFeed = syncingFlags.hasMoreFeedBackfill && base.feedEpisodes.isNotEmpty(),
            feedBackfillError = syncingFlags.feedBackfillError,
            podcastDetailState = detail.podcastDetail,
            episodeDetailState = detail.episodeDetail,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = PodcastsUiState(
            isLoggedIn = authStore.isLoggedIn,
            session = authStore.currentSession,
            route = computeEffectiveRoute(authStore.isLoggedIn, _browseStack.value, _overlayRoute.value),
            browseStack = _browseStack.value,
            nightModeSetting = appPreferences.nightModeSettingFlow.value,
            darkAppIcon = appPreferences.darkAppIconFlow.value,
            launcherIconStyle = appPreferences.launcherIconStyleFlow.value,
            nonEInkMode = appPreferences.nonEInkModeFlow.value,
            lightColorTheme = appPreferences.lightColorThemeFlow.value,
            darkColorTheme = appPreferences.darkColorThemeFlow.value,
            uiFontSelection = appPreferences.uiFontSelectionFlow.value,
            uiFontScalePercent = appPreferences.uiFontScalePercentFlow.value,
            userFonts = customFontStateFlow.value.userFonts,
            customFontGeneration = customFontStateFlow.value.generation,
            customFontFolderName = customFontStateFlow.value.folderName,
            isScanningCustomFonts = customFontStateFlow.value.isScanning,
            wifiOnlyDownloads = appPreferences.wifiOnlyDownloadsFlow.value,
            playbackSpeed = appPreferences.playbackSpeedFlow.value,
            kompaktPreviewMode = appPreferences.kompaktPreviewModeFlow.value,
            muditaKompaktMode = appPreferences.muditaKompaktModeFlow.value,
            muditaDisplayMode = appPreferences.muditaDisplayModeFlow.value,
            artworkVersion = artworkVersionFlow.value,
            queue = normalizeQueueForUi(syncCoordinator.queueFlow.value),
            feedEpisodes = normalizeFeedForUi(initialMergedFeed, initialNowPlaying?.uuid),
            subscribedPodcasts = initialSubscribedPodcasts,
            isSubscribedPodcastsSyncing = syncCoordinator.isSubscribedPodcastsSyncingFlow.value,
            podcastsLayoutMode = appPreferences.podcastsLayoutModeFlow.value,
            podcastsSortOrder = appPreferences.podcastsSortOrderFlow.value,
            podcastsShowTitles = appPreferences.podcastsShowTitlesFlow.value,
            selectedHomeTab = _selectedHomeTab.value,
            isFeedLoading = syncCoordinator.isFeedSyncingFlow.value,
            isFeedLoadingMore = initialBackfillState.isLoading,
            canLoadMoreFeed = initialBackfillState.hasMore && initialMergedFeed.isNotEmpty(),
            feedBackfillError = initialBackfillState.errorMessage,
            nowPlayingEpisode = initialNowPlaying,
            playbackState = playerController.playbackStateFlow.value,
            isSyncing = syncCoordinator.syncStatusFlow.value is SyncStatus.Syncing,
            storageStats = downloadController.storageStatsFlow.value,
        ),
    )

    init {
        // Resolve initial route once DB emits queue if logged in on cold launch
        viewModelScope.launch {
            syncCoordinator.queueFlow.collect { queue ->
                if (authStore.isLoggedIn &&
                    !hasUserNavigated &&
                    _overlayRoute.value == null &&
                    _browseStack.value == listOf(AppRoute.Queue) &&
                    queue.isNotEmpty()
                ) {
                    _overlayRoute.value = AppRoute.NowPlaying
                }
            }
        }

        // Refresh active PodcastDetail overlays from normalized media + detail mutations without ever hitting network.
        viewModelScope.launch {
            combine(
                mediaFlow,
                syncCoordinator.detailMutationVersionFlow,
                _browseStack,
                _overlayRoute,
            ) { media, detailMutationVersion, stack, overlayRoute ->
                if (overlayRoute != null) {
                    null
                } else {
                    val activeDetailRoute = stack.lastOrNull { it is AppRoute.PodcastDetail } as? AppRoute.PodcastDetail
                    if (activeDetailRoute == null) {
                        null
                    } else {
                        val podUuid = activeDetailRoute.podcastUuid
                        val activeHeadUuid = media.nowPlaying?.uuid?.takeIf { media.nowPlaying.podcastUuid == podUuid }
                        PodcastDetailOverlayTrigger(
                            activePodcastUuid = podUuid,
                            activeHeadUuid = activeHeadUuid,
                            queueProjection = media.queue
                                .filter { it.podcastUuid == podUuid }
                                .map { Triple(it.uuid, it.playingStatus, it.playedUpToMs) },
                            feedProjection = media.feedEpisodes
                                .filter { it.podcastUuid == podUuid }
                                .map { Triple(it.uuid, it.playingStatus, it.playedUpToMs) },
                            detailMutationVersion = detailMutationVersion,
                        )
                    }
                }
            }.distinctUntilChanged().collectLatest { trigger ->
                if (trigger == null || !authStore.isLoggedIn) return@collectLatest
                val currentState = _podcastDetailState.value
                if (currentState.podcastUuid != trigger.activePodcastUuid ||
                    currentState.detail == null ||
                    currentState.isLoading ||
                    currentState.isResolvingInitialDetail
                ) {
                    return@collectLatest
                }
                val updated = runCatching {
                    syncCoordinator.reapplyCachedPodcastDetailOverlays(
                        podcastUuid = trigger.activePodcastUuid,
                        fallbackDetail = currentState.detail,
                    )
                }.getOrNull() ?: return@collectLatest
                val newestFirst = isPodcastNewestFirst(trigger.activePodcastUuid)
                val normalized = normalizePodcastDetailForUi(
                    detail = updated,
                    activeNowPlayingUuid = syncCoordinator.nowPlayingFlow.value?.uuid,
                    newestFirst = newestFirst,
                )
                _podcastDetailState.update { st ->
                    if (st.podcastUuid == trigger.activePodcastUuid &&
                        (st.detail != normalized || st.newestFirst != newestFirst)
                    ) {
                        st.copy(detail = normalized, newestFirst = newestFirst)
                    } else {
                        st
                    }
                }
            }
        }

        // Reset Now Playing top bar mode whenever active episode changes; auto-load chapters/notes & artwork.
        viewModelScope.launch {
            combine(
                playerController.playbackStateFlow,
                syncCoordinator.nowPlayingFlow,
                authStore.sessionFlow,
                appPreferences.nonEInkModeFlow,
                _artworkRetryNonce,
            ) { playback, queueHead, session, nonEInkMode, retryNonce ->
                val activeUuid = playback.episodeUuid ?: queueHead?.uuid
                val podcastUuid = playback.podcastUuid.ifBlank { queueHead?.podcastUuid.orEmpty() }
                val fallbackArtUrl = queueHead?.takeIf { it.podcastUuid == podcastUuid }?.artworkUrl
                ActiveMediaKey(
                    activeUuid = activeUuid,
                    podcastUuid = podcastUuid,
                    fallbackArtUrl = fallbackArtUrl,
                    isLoggedIn = session != null,
                    sessionUuid = session?.uuid?.takeIf { it.isNotBlank() },
                    nonEInkMode = nonEInkMode,
                    retryNonce = retryNonce,
                )
            }.distinctUntilChanged().collect { key ->
                val (activeUuid, podcastUuid, fallbackArtUrl, isLoggedIn, sessionUuid, nonEInkMode, retryNonce) = key
                if (!isLoggedIn) {
                    lastObservedSessionUuid = null
                    resetUiStateForAuthOrAccountChange()
                    return@collect
                }
                val previousSessionUuid = lastObservedSessionUuid
                if (previousSessionUuid != null && sessionUuid != null && previousSessionUuid != sessionUuid) {
                    lastObservedSessionUuid = sessionUuid
                    resetUiStateForAuthOrAccountChange()
                } else if (sessionUuid != null) {
                    lastObservedSessionUuid = sessionUuid
                }
                if (activeUuid != lastObservedEpisodeUuid) {
                    lastObservedEpisodeUuid = activeUuid
                    _topBarMode.value = NowPlayingTopBarMode.Default
                    val currentOverlay = _overlayRoute.value
                    val nextEpisode = activeUuid?.let(::resolveEpisodeForUuid)
                    if (nextEpisode != null) {
                        when (currentOverlay) {
                            is AppRoute.Chapters -> _overlayRoute.value = AppRoute.Chapters(nextEpisode.uuid)
                            is AppRoute.Description -> _overlayRoute.value = AppRoute.Description(nextEpisode.uuid)
                            else -> Unit
                        }
                        loadNotesAndChapters(nextEpisode)
                    } else {
                        notesLoadJob?.cancel()
                        notesLoadJob = null
                        chaptersObserverJob?.cancel()
                        chaptersObserverJob = null
                        _notesState.value = NotesChaptersUiState()
                        if (currentOverlay is AppRoute.Chapters || currentOverlay is AppRoute.Description) {
                            _overlayRoute.value = null
                        }
                    }
                } else if (activeUuid != null && _notesState.value.episodeUuid != activeUuid) {
                    resolveEpisodeForUuid(activeUuid)?.let(::loadNotesAndChapters)
                }
                if (podcastUuid.isNotBlank()) {
                    if (lastRevalidatedNowPlayingPodcastUuid != null &&
                        lastRevalidatedNowPlayingPodcastUuid != podcastUuid
                    ) {
                        artworkRevalidateJob?.cancel()
                        artworkRevalidateJob = null
                        lastRevalidatedNowPlayingPodcastUuid = null
                    }
                    val alreadyLoaded = podcastUuid == loadedArtworkPodcastUuid && nonEInkMode == loadedArtworkColorMode
                    if (!alreadyLoaded) {
                        val requestKey = ArtworkLoadKey(
                            podcastUuid = podcastUuid,
                            fallbackArtUrl = fallbackArtUrl,
                            nonEInkMode = nonEInkMode,
                            retryNonce = retryNonce,
                        )
                        if (requestKey != inFlightArtworkKey || artworkLoadJob?.isActive != true) {
                            artworkLoadJob?.cancel()
                            inFlightArtworkKey = requestKey
                            val cachedBmp = cachedArtworkLookup(podcastUuid)
                            if (cachedBmp != null) {
                                inFlightArtworkKey = null
                                loadedArtworkPodcastUuid = podcastUuid
                                loadedArtworkColorMode = nonEInkMode
                                _artworkBitmap.value = podcastUuid to cachedBmp
                                scheduleNowPlayingArtworkRevalidation(podcastUuid, fallbackArtUrl)
                            } else {
                                loadedArtworkPodcastUuid = null
                                _artworkBitmap.value = podcastUuid to null
                                artworkLoadJob = viewModelScope.launch {
                                    val bmp = runCatchingNonCancellable {
                                        artworkLoader(podcastUuid, fallbackArtUrl)
                                    }.getOrNull()
                                    if (inFlightArtworkKey == requestKey) {
                                        inFlightArtworkKey = null
                                        if (bmp != null) {
                                            loadedArtworkPodcastUuid = podcastUuid
                                            loadedArtworkColorMode = nonEInkMode
                                            scheduleNowPlayingArtworkRevalidation(podcastUuid, fallbackArtUrl)
                                        } else {
                                            loadedArtworkPodcastUuid = null
                                        }
                                        _artworkBitmap.value = podcastUuid to bmp
                                    }
                                }
                            }
                        }
                    } else {
                        scheduleNowPlayingArtworkRevalidation(podcastUuid, fallbackArtUrl)
                    }
                } else {
                    artworkLoadJob?.cancel()
                    artworkRevalidateJob?.cancel()
                    artworkRevalidateJob = null
                    lastRevalidatedNowPlayingPodcastUuid = null
                    inFlightArtworkKey = null
                    loadedArtworkPodcastUuid = null
                    _artworkBitmap.value = "" to null
                }
            }
        }

        // Reload Now Playing cover bitmap whenever an existing disk entry is replaced by modified bytes.
        viewModelScope.launch {
            artworkVersionFlow.drop(1).collect {
                if (authStore.isLoggedIn) {
                    loadedArtworkPodcastUuid = null
                    _artworkRetryNonce.update { it + 1L }
                }
            }
        }

        // Retry missing artwork automatically when connectivity recovers or sync succeeds.
        networkMonitor?.let { monitor ->
            viewModelScope.launch {
                monitor.networkStateFlow.drop(1).collect { state ->
                    if (state.isConnected) {
                        retryMissingArtworkIfNeeded()
                    }
                }
            }
        }

        viewModelScope.launch {
            syncCoordinator.syncStatusFlow.drop(1).collect { status ->
                if (status is SyncStatus.Synced) {
                    retryMissingArtworkIfNeeded()
                }
            }
        }
    }

    private fun retryMissingArtworkIfNeeded() {
        if (!authStore.isLoggedIn || artworkLoadJob?.isActive == true) return
        val playback = playerController.playbackStateFlow.value
        val queueHead = syncCoordinator.nowPlayingFlow.value
        val podcastUuid = playback.podcastUuid.ifBlank { queueHead?.podcastUuid.orEmpty() }
        if (podcastUuid.isBlank()) return
        val currentColorMode = appPreferences.nonEInkModeFlow.value
        val alreadyLoaded = podcastUuid == loadedArtworkPodcastUuid &&
            currentColorMode == loadedArtworkColorMode
        if (!alreadyLoaded) {
            _artworkRetryNonce.update { it + 1L }
        }
    }

    private fun scheduleNowPlayingArtworkRevalidation(
        podcastUuid: String,
        fallbackArtUrl: String?,
    ) {
        if (!authStore.isLoggedIn || podcastUuid.isBlank()) return
        if (podcastUuid == lastRevalidatedNowPlayingPodcastUuid) return
        lastRevalidatedNowPlayingPodcastUuid = podcastUuid
        artworkRevalidateJob?.cancel()
        artworkRevalidateJob = viewModelScope.launch {
            runCatchingNonCancellable {
                artworkRevalidator(podcastUuid, fallbackArtUrl, false)
            }
        }
    }

    // =========================================================================
    // Navigation & Lifecycle
    // =========================================================================

    fun peekCachedThumbnailOrNull(podcastUuid: String): Bitmap? =
        if (authStore.isLoggedIn) cachedThumbnailLookup(podcastUuid) else null

    fun peekCachedArtwork(podcastUuid: String): Bitmap? =
        if (authStore.isLoggedIn) cachedArtworkLookup(podcastUuid) ?: cachedThumbnailLookup(podcastUuid) else null

    suspend fun loadThumbnailBitmap(podcastUuid: String, fallbackUrl: String?): Bitmap? {
        if (!authStore.isLoggedIn) return null
        return thumbnailLoader(podcastUuid, fallbackUrl)
    }

    suspend fun loadArtworkBitmap(podcastUuid: String, fallbackUrl: String?): Bitmap? {
        if (!authStore.isLoggedIn) return null
        return artworkLoader(podcastUuid, fallbackUrl)
    }

    private fun computeEffectiveRoute(
        isLoggedIn: Boolean,
        browseStack: List<BrowseRoute>,
        overlayRoute: AppRoute?,
    ): AppRoute = when {
        !isLoggedIn -> AppRoute.Login
        overlayRoute != null -> overlayRoute
        else -> browseStack.lastOrNull() ?: AppRoute.Queue
    }

    private fun currentEffectiveRoute(): AppRoute =
        computeEffectiveRoute(authStore.isLoggedIn, _browseStack.value, _overlayRoute.value)

    private fun updateProtectedDetailTargetsFromStack(stack: List<BrowseRoute>) {
        val activePodcast = (stack.lastOrNull { it is AppRoute.PodcastDetail } as? AppRoute.PodcastDetail)?.podcastUuid
        syncCoordinator.setActiveDetailPodcastUuid(activePodcast)
        val protectedEpisodes = stack.mapNotNullTo(HashSet()) { route ->
            (route as? AppRoute.EpisodeDetail)?.episodeUuid
        }
        syncCoordinator.setProtectedDetailEpisodeUuids(protectedEpisodes)
    }

    private fun resetUiStateForAuthOrAccountChange() {
        lastObservedEpisodeUuid = null
        hasUserNavigated = false
        _browseStack.value = listOf(AppRoute.Queue)
        _overlayRoute.value = null
        _selectedHomeTab.value = PodcastsHomeTab.UP_NEXT
        _topBarMode.value = NowPlayingTopBarMode.Default
        notesLoadJob?.cancel()
        notesLoadJob = null
        chaptersObserverJob?.cancel()
        chaptersObserverJob = null
        _notesState.value = NotesChaptersUiState()
        resetDetailStateOnAuthLoss()
        artworkLoadJob?.cancel()
        artworkRevalidateJob?.cancel()
        artworkRevalidateJob = null
        lastRevalidatedNowPlayingPodcastUuid = null
        inFlightArtworkKey = null
        loadedArtworkPodcastUuid = null
        _artworkBitmap.value = "" to null
    }

    private fun syncDetailStateWithBrowseStack(stack: List<BrowseRoute>) {
        if (stack.none { it is AppRoute.EpisodeDetail }) {
            episodeDetailNotesJob?.cancel()
            episodeDetailNotesJob = null
            episodeDetailChaptersJob?.cancel()
            episodeDetailChaptersJob = null
            _episodeDetailTarget.value = null
            _episodeDetailNotes.value = EpisodeDetailNotesState()
        }
        if (stack.none { it is AppRoute.PodcastDetail }) {
            podcastDetailLoadJob?.cancel()
            podcastDetailLoadJob = null
            _podcastDetailState.value = PodcastDetailUiState()
        }
    }

    private fun resetDetailStateOnAuthLoss() {
        podcastDetailLoadJob?.cancel()
        podcastDetailLoadJob = null
        episodeDetailChaptersJob?.cancel()
        episodeDetailChaptersJob = null
        episodeDetailNotesJob?.cancel()
        episodeDetailNotesJob = null
        podcastSortNewestFirstByUuid.clear()
        _podcastDetailState.value = PodcastDetailUiState()
        _episodeDetailTarget.value = null
        _episodeDetailNotes.value = EpisodeDetailNotesState()
        syncCoordinator.setActiveDetailPodcastUuid(null)
        syncCoordinator.setProtectedDetailEpisodeUuids(emptySet())
    }

    fun onForegroundStart() {
        if (authStore.isLoggedIn) {
            syncCoordinator.triggerSyncAsync(silent = true, forceEpisodeReconcile = true)
            if (_selectedHomeTab.value == PodcastsHomeTab.PODCASTS) {
                syncCoordinator.refreshSubscribedPodcastsAsync(force = false)
            }
            retryMissingArtworkIfNeeded()
        }
    }

    fun onBackgroundPollSync() {
        if (authStore.isLoggedIn) {
            syncCoordinator.triggerSyncAsync(silent = true)
        }
    }

    fun syncNow() {
        if (authStore.isLoggedIn) {
            if (_selectedHomeTab.value == PodcastsHomeTab.PODCASTS) {
                syncCoordinator.refreshSubscribedPodcastsAsync(force = true)
            } else {
                syncCoordinator.triggerSyncAsync(silent = false, forceFeed = true)
            }
            retryMissingArtworkIfNeeded()
        }
    }

    fun collapsePlayerSheet() {
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = null
    }

    fun openNowPlaying() {
        hasUserNavigated = true
        _overlayRoute.value = AppRoute.NowPlaying
        retryMissingArtworkIfNeeded()
    }

    fun openPodcastDetail(
        podcastUuid: String,
        fallbackTitle: String = "",
        fallbackAuthor: String = "",
    ) {
        val cleanUuid = podcastUuid.trim()
        if (cleanUuid.isEmpty()) return
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = null

        val currentStack = _browseStack.value
        val isReturningToExistingDetail =
            (currentStack.size >= 2 &&
                currentStack.last() is AppRoute.EpisodeDetail &&
                currentStack[currentStack.lastIndex - 1] == AppRoute.PodcastDetail(cleanUuid)) ||
            currentStack.lastOrNull() == AppRoute.PodcastDetail(cleanUuid)
        val nextStack = when {
            currentStack.size >= 2 &&
                currentStack.last() is AppRoute.EpisodeDetail &&
                currentStack[currentStack.lastIndex - 1] == AppRoute.PodcastDetail(cleanUuid) -> {
                // Pop EpisodeDetail to reveal PodcastDetail directly below on stack
                currentStack.dropLast(1)
            }
            currentStack.lastOrNull() == AppRoute.PodcastDetail(cleanUuid) -> currentStack
            else -> currentStack + AppRoute.PodcastDetail(cleanUuid)
        }
        _browseStack.value = nextStack
        updateProtectedDetailTargetsFromStack(nextStack)
        syncDetailStateWithBrowseStack(nextStack)
        if (isReturningToExistingDetail && hasLoadedFullPodcastDetail(cleanUuid)) {
            refreshPodcastDetailOverlaysOnly(cleanUuid)
        } else {
            loadPodcastDetail(
                podcastUuid = cleanUuid,
                forceRefresh = false,
                fallbackTitle = fallbackTitle,
                fallbackAuthor = fallbackAuthor,
            )
        }
    }

    fun refreshPodcastDetail(podcastUuid: String) {
        val cleanUuid = podcastUuid.trim()
        if (cleanUuid.isEmpty()) return
        loadPodcastDetail(podcastUuid = cleanUuid, forceRefresh = true)
    }

    fun togglePodcastDetailSortOrder() {
        val current = _podcastDetailState.value
        val podUuid = current.podcastUuid?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val nextNewestFirst = !isPodcastNewestFirst(podUuid)
        podcastSortNewestFirstByUuid[podUuid] = nextNewestFirst
        val nowPlayingUuid = syncCoordinator.nowPlayingFlow.value?.uuid
        _podcastDetailState.update { st ->
            if (st.podcastUuid == podUuid) {
                val updatedDetail = st.detail?.let { detail ->
                    normalizePodcastDetailForUi(
                        detail = detail,
                        activeNowPlayingUuid = nowPlayingUuid,
                        newestFirst = nextNewestFirst,
                    )
                }
                st.copy(
                    detail = updatedDetail,
                    newestFirst = nextNewestFirst,
                )
            } else {
                st
            }
        }
    }

    private fun isPodcastNewestFirst(podcastUuid: String): Boolean =
        podcastSortNewestFirstByUuid[podcastUuid] ?: true

    private fun hasLoadedFullPodcastDetail(podcastUuid: String): Boolean {
        val current = _podcastDetailState.value
        val detail = current.detail
        return current.podcastUuid == podcastUuid &&
            detail != null &&
            !detail.isFromOfflineFallback &&
            detail.episodes.isNotEmpty()
    }

    private fun refreshPodcastDetailOverlaysOnly(podcastUuid: String) {
        podcastDetailLoadJob?.cancel()
        val fallbackDetail = _podcastDetailState.value
            .takeIf { it.podcastUuid == podcastUuid }
            ?.detail
        podcastDetailLoadJob = viewModelScope.launch {
            val updated = runCatching {
                syncCoordinator.reapplyCachedPodcastDetailOverlays(
                    podcastUuid = podcastUuid,
                    fallbackDetail = fallbackDetail,
                )
            }.getOrNull()
            if (updated == null) {
                _podcastDetailState.update { st ->
                    if (st.podcastUuid == podcastUuid && st.isLoading) {
                        st.copy(isLoading = false)
                    } else {
                        st
                    }
                }
                return@launch
            }
            val newestFirst = isPodcastNewestFirst(podcastUuid)
            val normalized = normalizePodcastDetailForUi(
                detail = updated,
                activeNowPlayingUuid = syncCoordinator.nowPlayingFlow.value?.uuid,
                newestFirst = newestFirst,
            )
            _podcastDetailState.update { st ->
                if (st.podcastUuid == podcastUuid &&
                    (st.detail != normalized || st.newestFirst != newestFirst || st.isLoading)
                ) {
                    st.copy(
                        detail = normalized,
                        isLoading = false,
                        newestFirst = newestFirst,
                    )
                } else {
                    st
                }
            }
        }
    }

    private fun loadPodcastDetail(
        podcastUuid: String,
        forceRefresh: Boolean,
        fallbackTitle: String = "",
        fallbackAuthor: String = "",
    ) {
        podcastDetailLoadJob?.cancel()
        val existing = _podcastDetailState.value.takeIf { it.podcastUuid == podcastUuid }?.detail
        val subscribed = syncCoordinator.subscribedPodcastsFlow.value.firstOrNull { it.uuid == podcastUuid }
        val initialNewestFirst = isPodcastNewestFirst(podcastUuid)
        val seededDetail = existing ?: PodcastDetailData(
            podcastUuid = podcastUuid,
            title = subscribed?.title?.takeIf { it.isNotBlank() } ?: fallbackTitle,
            author = subscribed?.author?.takeIf { it.isNotBlank() } ?: fallbackAuthor,
            description = "",
            artworkUrl = subscribed?.thumbnailUrl,
            sortOrder = if (initialNewestFirst) {
                PodcastEpisodesSortOrder.DATE_NEWEST
            } else {
                PodcastEpisodesSortOrder.DATE_OLDEST
            },
            episodes = emptyList(),
            isFromOfflineFallback = false,
        ).takeIf { it.title.isNotBlank() || it.author.isNotBlank() }
        val fallbackArtUrl = existing?.artworkUrl ?: subscribed?.thumbnailUrl

        if (forceRefresh) {
            _podcastDetailState.value = PodcastDetailUiState(
                podcastUuid = podcastUuid,
                detail = seededDetail,
                isLoading = true,
                isResolvingInitialDetail = false,
                errorMessage = null,
                newestFirst = initialNewestFirst,
            )
            podcastDetailLoadJob = viewModelScope.launch {
                coroutineScope {
                    val detailDeferred = async {
                        runCatchingNonCancellable {
                            syncCoordinator.fetchPodcastDetail(podcastUuid, forceRefresh = true)
                        }.getOrNull()
                    }
                    val artworkDeferred = async {
                        runCatchingNonCancellable {
                            artworkRevalidator(podcastUuid, fallbackArtUrl, true)
                        }.getOrNull()
                    }
                    val loaded = detailDeferred.await()
                    publishLoadedPodcastDetail(podcastUuid, loaded, forceRefresh = true)
                    artworkDeferred.await()
                }
            }
            return
        }

        val shouldResolveSilently = seededDetail?.episodes.isNullOrEmpty()
        _podcastDetailState.value = PodcastDetailUiState(
            podcastUuid = podcastUuid,
            detail = seededDetail,
            isLoading = false,
            isResolvingInitialDetail = shouldResolveSilently,
            errorMessage = null,
            newestFirst = initialNewestFirst,
        )

        podcastDetailLoadJob = viewModelScope.launch {
            val instant = runCatchingNonCancellable {
                syncCoordinator.getCachedPodcastDetailInstant(podcastUuid)
            }.getOrNull()
            if (instant != null) {
                if (_podcastDetailState.value.podcastUuid != podcastUuid) return@launch
                val newestFirst = isPodcastNewestFirst(podcastUuid)
                val normalized = normalizePodcastDetailForUi(
                    detail = instant,
                    activeNowPlayingUuid = syncCoordinator.nowPlayingFlow.value?.uuid,
                    newestFirst = newestFirst,
                )
                _podcastDetailState.value = PodcastDetailUiState(
                    podcastUuid = podcastUuid,
                    detail = normalized,
                    isLoading = false,
                    isResolvingInitialDetail = false,
                    errorMessage = null,
                    newestFirst = newestFirst,
                )
                _detailCacheNonce.update { it + 1L }

                coroutineScope {
                    val swrDeferred = async {
                        runCatchingNonCancellable {
                            syncCoordinator.revalidatePodcastDetailIfStale(podcastUuid, forceRefresh = false)
                        }.getOrNull()
                    }
                    val artworkDeferred = async {
                        runCatchingNonCancellable {
                            artworkRevalidator(podcastUuid, normalized.artworkUrl ?: fallbackArtUrl, false)
                        }.getOrNull()
                    }
                    val updated = swrDeferred.await()
                    if (updated != null &&
                        !updated.isFromOfflineFallback &&
                        _podcastDetailState.value.podcastUuid == podcastUuid
                    ) {
                        val currentNewestFirst = isPodcastNewestFirst(podcastUuid)
                        val updatedNormalized = normalizePodcastDetailForUi(
                            detail = updated,
                            activeNowPlayingUuid = syncCoordinator.nowPlayingFlow.value?.uuid,
                            newestFirst = currentNewestFirst,
                        )
                        _podcastDetailState.update { st ->
                            if (st.podcastUuid == podcastUuid) {
                                st.copy(
                                    detail = updatedNormalized,
                                    isLoading = false,
                                    isResolvingInitialDetail = false,
                                    errorMessage = null,
                                    newestFirst = currentNewestFirst,
                                )
                            } else {
                                st
                            }
                        }
                        _detailCacheNonce.update { it + 1L }
                    }
                    artworkDeferred.await()
                }
            } else {
                _podcastDetailState.update { st ->
                    if (st.podcastUuid == podcastUuid) {
                        st.copy(
                            isLoading = true,
                            isResolvingInitialDetail = false,
                            errorMessage = null,
                        )
                    } else {
                        st
                    }
                }
                val loaded = runCatchingNonCancellable {
                    syncCoordinator.fetchPodcastDetail(podcastUuid, forceRefresh = false)
                }.getOrNull()
                publishLoadedPodcastDetail(podcastUuid, loaded, forceRefresh = false)
            }
        }
    }

    private fun publishLoadedPodcastDetail(
        podcastUuid: String,
        loaded: PodcastDetailData?,
        forceRefresh: Boolean,
    ) {
        if (_podcastDetailState.value.podcastUuid != podcastUuid) return
        val currentDetail = _podcastDetailState.value.detail
        val hasExistingFullCatalog = currentDetail != null &&
            !currentDetail.isFromOfflineFallback &&
            currentDetail.episodes.isNotEmpty()
        val newestFirst = isPodcastNewestFirst(podcastUuid)
        if (loaded != null) {
            if (loaded.isFromOfflineFallback && hasExistingFullCatalog) {
                _podcastDetailState.update { st ->
                    if (st.podcastUuid == podcastUuid) {
                        st.copy(
                            isLoading = false,
                            isResolvingInitialDetail = false,
                            errorMessage = null,
                            newestFirst = newestFirst,
                        )
                    } else {
                        st
                    }
                }
                if (forceRefresh) {
                    _actionToastEvents.tryEmit("Couldn't refresh episodes.")
                }
            } else {
                val normalized = normalizePodcastDetailForUi(
                    detail = loaded,
                    activeNowPlayingUuid = syncCoordinator.nowPlayingFlow.value?.uuid,
                    newestFirst = newestFirst,
                )
                val errorMsg = if (normalized.episodes.isEmpty() && loaded.isFromOfflineFallback) {
                    "Unable to load podcast episodes.\nPull down to refresh."
                } else {
                    null
                }
                _podcastDetailState.value = PodcastDetailUiState(
                    podcastUuid = podcastUuid,
                    detail = normalized,
                    isLoading = false,
                    isResolvingInitialDetail = false,
                    errorMessage = errorMsg,
                    newestFirst = newestFirst,
                )
                _detailCacheNonce.update { it + 1L }
            }
        } else {
            _podcastDetailState.update { st ->
                if (st.podcastUuid == podcastUuid) {
                    val hasEpisodes = st.detail?.episodes?.isNotEmpty() == true
                    st.copy(
                        isLoading = false,
                        isResolvingInitialDetail = false,
                        errorMessage = if (!hasEpisodes) {
                            "Unable to load podcast episodes.\nPull down to refresh."
                        } else {
                            null
                        },
                        newestFirst = newestFirst,
                    )
                } else {
                    st
                }
            }
            if (forceRefresh && hasExistingFullCatalog) {
                _actionToastEvents.tryEmit("Couldn't refresh episodes.")
            }
        }
    }

    private inline fun <T> runCatchingNonCancellable(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Result.failure(t)
        }

    fun openEpisodeDetail(episode: QueuedEpisodeEntity) {
        openEpisodeDetail(
            candidate = episode.toQueueCandidate(),
            publishedEpochMs = parsePublishedEpochMs(episode.publishedIso),
        )
    }

    fun openEpisodeDetail(episode: FeedEpisodeEntity) {
        openEpisodeDetail(
            candidate = episode.toQueueCandidate(),
            publishedEpochMs = episode.publishedEpochMs,
        )
    }

    fun openEpisodeDetail(episode: PodcastDetailEpisode) {
        openEpisodeDetail(
            candidate = episode.toQueueCandidate(),
            publishedEpochMs = episode.publishedEpochMs,
        )
    }

    fun openEpisodeDetail(
        candidate: QueueCandidate,
        publishedEpochMs: Long = 0L,
    ) {
        if (candidate.uuid.isBlank()) return
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = null

        val targetRoute = AppRoute.EpisodeDetail(
            episodeUuid = candidate.uuid,
            podcastUuid = candidate.podcastUuid,
        )
        val currentStack = _browseStack.value
        val nextStack = if (currentStack.lastOrNull() == targetRoute) {
            currentStack
        } else {
            currentStack + targetRoute
        }
        _browseStack.value = nextStack
        updateProtectedDetailTargetsFromStack(nextStack)

        val resolvedEpochMs = publishedEpochMs.takeIf { it > 0L }
            ?: parsePublishedEpochMs(candidate.publishedIso)
        _episodeDetailTarget.value = EpisodeDetailTarget(
            candidate = candidate,
            publishedEpochMs = resolvedEpochMs,
        )
        loadEpisodeDetailNotesAndChapters(candidate.uuid, candidate.podcastUuid)
    }

    private fun loadEpisodeDetailNotesAndChapters(
        episodeUuid: String,
        podcastUuid: String,
    ) {
        episodeDetailNotesJob?.cancel()
        episodeDetailChaptersJob?.cancel()

        val previous = _episodeDetailNotes.value.takeIf { it.episodeUuid == episodeUuid }
        _episodeDetailNotes.value = EpisodeDetailNotesState(
            episodeUuid = episodeUuid,
            isLoading = true,
            hasTransientFailure = false,
            showNotes = previous?.showNotes ?: ParsedShowNotes("", emptyList()),
            chapters = previous?.chapters ?: emptyList(),
        )

        episodeDetailChaptersJob = viewModelScope.launch {
            chapterExtractor.observeChapters(episodeUuid)
                .catch { emit(emptyList()) }
                .collect { liveChapters ->
                    _episodeDetailNotes.update { st ->
                        if (st.episodeUuid == episodeUuid) st.copy(chapters = liveChapters) else st
                    }
                }
        }

        episodeDetailNotesJob = viewModelScope.launch {
            val localAudioPath = syncCoordinator.queueFlow.value
                .firstOrNull { it.uuid == episodeUuid }
                ?.localAudioPath
            val loaded = runCatching {
                chapterExtractor.loadNotesAndChapters(
                    target = EpisodeNotesTarget(
                        episodeUuid = episodeUuid,
                        podcastUuid = podcastUuid,
                        localAudioPath = localAudioPath,
                    ),
                    forceRefreshRemote = false,
                )
            }.getOrNull()
            _episodeDetailNotes.update { st ->
                if (st.episodeUuid == episodeUuid) {
                    if (loaded != null) {
                        st.copy(
                            isLoading = false,
                            hasTransientFailure = loaded.hasTransientFailure,
                            showNotes = loaded.showNotes,
                            chapters = loaded.chapters.ifEmpty { st.chapters },
                        )
                    } else {
                        st.copy(
                            isLoading = false,
                            hasTransientFailure = true,
                        )
                    }
                } else {
                    st
                }
            }
        }
    }

    private fun returnToTarget(route: AppRoute): AppRoute = when (route) {
        is AppRoute.Settings -> route.returnTo
        is AppRoute.AppearanceSettings -> route.returnTo
        is AppRoute.UiFontPicker -> route.returnTo
        is AppRoute.DevSettings -> route.returnTo
        else -> route
    }

    private fun sanitizeReturnRoute(route: AppRoute): AppRoute =
        sanitizePodcastsReturnRoute(route)

    fun openSettings() {
        hasUserNavigated = true
        _overlayRoute.value = AppRoute.Settings(returnTo = returnToTarget(currentEffectiveRoute()))
    }

    fun openAppearanceSettings() {
        hasUserNavigated = true
        val returnTarget = returnToTarget(currentEffectiveRoute())
        _overlayRoute.value = AppRoute.AppearanceSettings(returnTo = returnTarget)
    }

    fun openUiFontPicker() {
        hasUserNavigated = true
        val returnTarget = returnToTarget(currentEffectiveRoute())
        _overlayRoute.value = AppRoute.UiFontPicker(returnTo = returnTarget)
    }

    fun openDevSettings() {
        hasUserNavigated = true
        val returnTarget = returnToTarget(currentEffectiveRoute())
        refreshStorageStats()
        _overlayRoute.value = AppRoute.DevSettings(returnTo = returnTarget)
    }

    fun openChapters() {
        val targetEpisode = currentActiveEpisode() ?: return
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = AppRoute.Chapters(episodeUuid = targetEpisode.uuid)
        ensureNotesAndChaptersLoaded(targetEpisode)
    }

    fun openDescription() {
        val targetEpisode = currentActiveEpisode() ?: return
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = AppRoute.Description(episodeUuid = targetEpisode.uuid)
        ensureNotesAndChaptersLoaded(targetEpisode)
    }

    fun preloadNotesAndChaptersForActiveEpisode() {
        val targetEpisode = currentActiveEpisode() ?: return
        ensureNotesAndChaptersLoaded(targetEpisode)
    }

    fun resetTopBarMode() {
        if (_topBarMode.value != NowPlayingTopBarMode.Default) {
            _topBarMode.value = NowPlayingTopBarMode.Default
        }
    }

    private fun ensureNotesAndChaptersLoaded(episode: QueuedEpisodeEntity) {
        val current = _notesState.value
        if (current.episodeUuid != episode.uuid || (!current.isLoading && current.hasTransientFailure)) {
            loadNotesAndChapters(episode)
        }
    }

    /**
     * Handles Android system Back press. Returns `true` if handled internally, `false` to let system exit.
     */
    fun navigateBack(): Boolean {
        val current = currentEffectiveRoute()
        return when (current) {
            AppRoute.Login -> false
            is AppRoute.Chapters, is AppRoute.Description -> {
                _overlayRoute.value = AppRoute.NowPlaying
                true
            }
            is AppRoute.Settings -> {
                val sanitized = sanitizeReturnRoute(current.returnTo)
                _overlayRoute.value = when (sanitized) {
                    AppRoute.NowPlaying,
                    is AppRoute.Chapters,
                    is AppRoute.Description -> sanitized
                    else -> null
                }
                true
            }
            is AppRoute.AppearanceSettings -> {
                _overlayRoute.value = AppRoute.Settings(returnTo = sanitizeReturnRoute(current.returnTo))
                true
            }
            is AppRoute.UiFontPicker -> {
                _overlayRoute.value = AppRoute.Settings(returnTo = sanitizeReturnRoute(current.returnTo))
                true
            }
            is AppRoute.DevSettings -> {
                _overlayRoute.value = AppRoute.Settings(returnTo = sanitizeReturnRoute(current.returnTo))
                true
            }
            AppRoute.NowPlaying -> {
                if (_topBarMode.value != NowPlayingTopBarMode.Default) {
                    _topBarMode.value = NowPlayingTopBarMode.Default
                    true
                } else {
                    collapsePlayerSheet()
                    true
                }
            }
            is AppRoute.PodcastDetail,
            is AppRoute.EpisodeDetail,
            AppRoute.Queue -> {
                val stack = _browseStack.value
                if (stack.size > 1) {
                    val popped = stack.dropLast(1)
                    val newTop = popped.lastOrNull()
                    val resolvedEpisodeCandidate = if (newTop is AppRoute.EpisodeDetail &&
                        _episodeDetailTarget.value?.candidate?.uuid != newTop.episodeUuid
                    ) {
                        resolveCandidateForEpisode(newTop.episodeUuid, newTop.podcastUuid)
                    } else {
                        null
                    }
                    _browseStack.value = popped
                    updateProtectedDetailTargetsFromStack(popped)
                    syncDetailStateWithBrowseStack(popped)
                    when (newTop) {
                        is AppRoute.PodcastDetail -> {
                            if (hasLoadedFullPodcastDetail(newTop.podcastUuid)) {
                                refreshPodcastDetailOverlaysOnly(newTop.podcastUuid)
                            } else {
                                loadPodcastDetail(
                                    podcastUuid = newTop.podcastUuid,
                                    forceRefresh = false,
                                )
                            }
                        }
                        is AppRoute.EpisodeDetail -> {
                            if (_episodeDetailTarget.value?.candidate?.uuid != newTop.episodeUuid) {
                                (resolvedEpisodeCandidate
                                    ?: resolveCandidateForEpisode(newTop.episodeUuid, newTop.podcastUuid))?.let { cand ->
                                    _episodeDetailTarget.value = EpisodeDetailTarget(
                                        candidate = cand,
                                        publishedEpochMs = parsePublishedEpochMs(cand.publishedIso),
                                    )
                                    loadEpisodeDetailNotesAndChapters(cand.uuid, cand.podcastUuid)
                                }
                            }
                        }
                        else -> Unit
                    }
                    true
                } else {
                    false
                }
            }
        }
    }

    // =========================================================================
    // Auth
    // =========================================================================

    fun signIn(email: String, password: String) {
        val trimmedEmail = email.trim()
        if (trimmedEmail.isBlank() || password.isEmpty()) {
            _loginState.value = LoginUiState(
                isSubmitting = false,
                errorMessage = "Enter both email and password.",
            )
            return
        }
        if (_loginState.value.isSubmitting) return

        viewModelScope.launch {
            _loginState.value = LoginUiState(isSubmitting = true, errorMessage = null)
            val result = syncCoordinator.signIn(trimmedEmail, password)
            result.fold(
                onSuccess = {
                    _loginState.value = LoginUiState(isSubmitting = false, errorMessage = null)
                    hasUserNavigated = true
                    resetDetailStateOnAuthLoss()
                    val hasQueue = syncCoordinator.queueFlow.value.isNotEmpty() ||
                        withTimeoutOrNull(400L) {
                            syncCoordinator.queueFlow.first { it.isNotEmpty() }
                        } != null
                    _browseStack.value = listOf(AppRoute.Queue)
                    _overlayRoute.value = if (hasQueue) AppRoute.NowPlaying else null
                },
                onFailure = { error ->
                    _loginState.value = LoginUiState(
                        isSubmitting = false,
                        errorMessage = error.message?.takeIf { it.isNotBlank() } ?: "Sign in failed. Check your credentials.",
                    )
                },
            )
        }
    }

    fun clearLoginError() {
        if (_loginState.value.errorMessage != null) {
            _loginState.update { it.copy(errorMessage = null) }
        }
    }

    fun signOut() {
        viewModelScope.launch {
            hasUserNavigated = false
            _selectedHomeTab.value = PodcastsHomeTab.UP_NEXT
            _topBarMode.value = NowPlayingTopBarMode.Default
            notesLoadJob?.cancel()
            notesLoadJob = null
            chaptersObserverJob?.cancel()
            chaptersObserverJob = null
            _notesState.value = NotesChaptersUiState()
            resetDetailStateOnAuthLoss()
            syncCoordinator.signOut()
            _browseStack.value = listOf(AppRoute.Queue)
            _overlayRoute.value = null
        }
    }

    // =========================================================================
    // Playback & Queue Actions
    // =========================================================================

    fun togglePlayPause() {
        playerController.togglePlayPause()
    }

    fun pauseActivePlayback() {
        playerController.pause()
    }

    fun skipBack15s() {
        playerController.skipBack15s()
    }

    fun skipForward30s() {
        playerController.skipForward30s()
    }

    fun skipToNextChapter() {
        val initialUuid = playerController.playbackStateFlow.value.episodeUuid
            ?: syncCoordinator.nowPlayingFlow.value?.uuid
            ?: return
        if (_notesState.value.episodeUuid != initialUuid || _notesState.value.chapters.isEmpty()) return
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val livePosMs = playerController.readCurrentPositionMs().coerceAtLeast(0L)
            val activeUuid = playerController.playbackStateFlow.value.episodeUuid
                ?: syncCoordinator.nowPlayingFlow.value?.uuid
                ?: return@launch
            val notes = _notesState.value
            if (notes.episodeUuid != activeUuid || notes.chapters.isEmpty()) return@launch
            val targetMs = ChapterExtractor.nextChapterStartMs(notes.chapters, livePosMs) ?: return@launch
            playerController.seekTo(targetMs)
        }
    }

    fun skipToPreviousChapter() {
        val initialUuid = playerController.playbackStateFlow.value.episodeUuid
            ?: syncCoordinator.nowPlayingFlow.value?.uuid
            ?: return
        if (_notesState.value.episodeUuid != initialUuid || _notesState.value.chapters.isEmpty()) return
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val livePosMs = playerController.readCurrentPositionMs().coerceAtLeast(0L)
            val activeUuid = playerController.playbackStateFlow.value.episodeUuid
                ?: syncCoordinator.nowPlayingFlow.value?.uuid
                ?: return@launch
            val notes = _notesState.value
            if (notes.episodeUuid != activeUuid || notes.chapters.isEmpty()) return@launch
            val targetMs = ChapterExtractor.previousChapterTargetMs(notes.chapters, livePosMs)
                ?: if (livePosMs > 0L) 0L else return@launch
            playerController.seekTo(targetMs)
        }
    }

    fun seekTo(positionMs: Long) {
        playerController.seekTo(positionMs)
    }

    fun refreshPlaybackPosition() {
        viewModelScope.launch {
            playerController.readCurrentPositionMs()
        }
    }

    fun selectHomeTab(tab: PodcastsHomeTab) {
        hasUserNavigated = true
        if (_selectedHomeTab.value == tab) return
        _selectedHomeTab.value = tab
        if (!authStore.isLoggedIn) return
        when (tab) {
            PodcastsHomeTab.PODCASTS -> syncCoordinator.refreshSubscribedPodcastsAsync(force = false)
            PodcastsHomeTab.FEED -> syncCoordinator.refreshFeedIfStaleAsync()
            PodcastsHomeTab.UP_NEXT -> Unit
        }
    }

    fun loadMoreFeedEpisodes(retry: Boolean = false) {
        if (!authStore.isLoggedIn) return
        syncCoordinator.loadMoreFeedEpisodes(retry = retry)
    }

    fun setPodcastsLayoutMode(mode: PodcastsLayoutMode) {
        appPreferences.setPodcastsLayoutMode(mode)
    }

    fun setPodcastsSortOrder(order: PodcastsSortOrder) {
        appPreferences.setPodcastsSortOrder(order)
    }

    fun setPodcastsShowTitles(show: Boolean) {
        appPreferences.setPodcastsShowTitles(show)
    }

    fun onQueueEpisodeClicked(episode: QueuedEpisodeEntity) {
        openEpisodeDetail(episode)
    }

    fun onFeedEpisodeClicked(episode: FeedEpisodeEntity) {
        openEpisodeDetail(episode)
    }

    fun onPlayQueueEpisodeNow(episode: QueuedEpisodeEntity) {
        onPlayCandidateNow(episode.toQueueCandidate())
    }

    fun onPlayFeedEpisodeNow(episode: FeedEpisodeEntity) {
        onPlayCandidateNow(episode.toQueueCandidate())
    }

    fun onPlayCandidateNow(
        candidate: QueueCandidate,
        startPositionMs: Long? = null,
    ) {
        if (candidate.uuid.isBlank()) return
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = AppRoute.NowPlaying
        viewModelScope.launch {
            playerController.playCandidateNow(candidate, startPositionMs = startPositionMs)
        }
    }

    private inline fun runQueueMutation(
        toastText: String,
        crossinline block: suspend () -> Boolean,
    ) {
        viewModelScope.launch {
            if (block()) {
                _actionToastEvents.tryEmit(toastText)
            }
        }
    }

    fun onPlayFeedNext(episode: FeedEpisodeEntity) =
        runQueueMutation("Added to Play Next") { playerController.playFeedEpisodeNext(episode) }

    fun onPlayFeedLast(episode: FeedEpisodeEntity) =
        runQueueMutation("Added to Play Last") { playerController.playFeedEpisodeLast(episode) }

    fun onPlayUpNextNext(episode: QueuedEpisodeEntity) =
        runQueueMutation("Moved to Play Next") { playerController.playNext(episode) }

    fun onPlayUpNextLast(episode: QueuedEpisodeEntity) =
        runQueueMutation("Moved to Play Last") { playerController.playLast(episode) }

    fun onRemoveFromUpNext(episode: QueuedEpisodeEntity) =
        runQueueMutation("Removed from Up Next") { playerController.removeFromUpNext(episode.uuid) }

    fun onMoveUpNextEpisodeBy(episode: QueuedEpisodeEntity, delta: Int) {
        if (delta == 0) return
        viewModelScope.launch {
            playerController.moveUpNextEpisodeBy(episode.uuid, delta)
        }
    }

    fun onReorderUpNext(orderedTailUuids: List<String>, expectedHeadUuid: String?) {
        viewModelScope.launch {
            playerController.reorderUpNext(orderedTailUuids, expectedHeadUuid)
        }
    }

    fun onPlayCandidateNext(candidate: QueueCandidate, alreadyQueued: Boolean = false) =
        runQueueMutation(if (alreadyQueued) "Moved to Play Next" else "Added to Play Next") {
            playerController.playCandidateNext(candidate)
        }

    fun onPlayCandidateLast(candidate: QueueCandidate, alreadyQueued: Boolean = false) =
        runQueueMutation(if (alreadyQueued) "Moved to Play Last" else "Added to Play Last") {
            playerController.playCandidateLast(candidate)
        }

    fun onRemoveCandidateFromUpNext(episodeUuid: String) =
        runQueueMutation("Removed from Up Next") { playerController.removeFromUpNext(episodeUuid) }

    fun onMarkCandidatePlayed(candidate: QueueCandidate) {
        val pb = playerController.playbackStateFlow.value
        val autoPlayNext = (pb.isPlaying || pb.isBuffering) && pb.episodeUuid == candidate.uuid
        runQueueMutation("Marked as played") {
            val succeeded = playerController.markCandidatePlayed(candidate, autoPlayNext = autoPlayNext)
            if (succeeded) {
                _episodeDetailTarget.update { current ->
                    if (current != null && current.candidate.uuid == candidate.uuid) {
                        val durSec = current.candidate.durationSec.takeIf { it > 0L }
                            ?: candidate.durationSec.takeIf { it > 0L }
                            ?: (current.candidate.playedUpToMs / 1000L)
                        current.copy(
                            candidate = current.candidate.copy(
                                durationSec = durSec,
                                playedUpToMs = durSec * 1000L,
                                playingStatus = EpisodePlayingStatus.COMPLETED.code,
                            ),
                        )
                    } else {
                        current
                    }
                }
            }
            succeeded
        }
    }

    fun onMarkCandidateUnplayed(candidate: QueueCandidate) =
        runQueueMutation("Marked as unplayed") {
            val succeeded = playerController.markCandidateUnplayed(candidate)
            if (succeeded) {
                _episodeDetailTarget.update { current ->
                    if (current != null && current.candidate.uuid == candidate.uuid) {
                        current.copy(
                            candidate = current.candidate.copy(
                                playedUpToMs = 0L,
                                playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                            ),
                        )
                    } else {
                        current
                    }
                }
            }
            succeeded
        }

    // =========================================================================
    // Now Playing 3-State In-Place Top Bar
    // =========================================================================

    fun onSpeedButtonClicked() {
        _topBarMode.value = NowPlayingTopBarMode.SpeedStrip
    }

    fun onSpeedSelected(speed: Float) {
        playerController.setPlaybackSpeed(speed)
        _topBarMode.value = NowPlayingTopBarMode.Default
    }

    fun onMarkPlayedClicked() {
        _topBarMode.value = NowPlayingTopBarMode.ConfirmMarkPlayed
    }

    fun onCancelMarkPlayed() {
        _topBarMode.value = NowPlayingTopBarMode.Default
    }

    fun onConfirmMarkPlayed() {
        _topBarMode.value = NowPlayingTopBarMode.Default
        val pb = playerController.playbackStateFlow.value
        val autoPlayNext = pb.isPlaying || pb.isBuffering
        viewModelScope.launch {
            playerController.markCurrentPlayed(autoPlayNext = autoPlayNext)
        }
    }

    // =========================================================================
    // Notes & Chapters
    // =========================================================================

    fun loadNotesAndChapters(episode: QueuedEpisodeEntity, forceRefreshRemote: Boolean = false) {
        notesLoadJob?.cancel()
        chaptersObserverJob?.cancel()

        _notesState.value = NotesChaptersUiState(
            episodeUuid = episode.uuid,
            podcastTitle = episode.podcastTitle,
            episodeTitle = episode.title,
            isLoading = true,
            hasTransientFailure = false,
            showNotes = _notesState.value.takeIf { it.episodeUuid == episode.uuid }?.showNotes
                ?: ParsedShowNotes("", emptyList()),
            chapters = _notesState.value.takeIf { it.episodeUuid == episode.uuid }?.chapters
                ?: emptyList(),
        )

        chaptersObserverJob = viewModelScope.launch {
            chapterExtractor.observeChapters(episode.uuid)
                .catch { emit(emptyList()) }
                .collect { liveChapters ->
                    _notesState.update { state ->
                        if (state.episodeUuid == episode.uuid) {
                            state.copy(chapters = liveChapters)
                        } else {
                            state
                        }
                    }
                }
        }

        notesLoadJob = viewModelScope.launch {
            val loaded = runCatching {
                chapterExtractor.loadNotesAndChapters(episode, forceRefreshRemote = forceRefreshRemote)
            }.getOrNull()
            _notesState.update { state ->
                if (state.episodeUuid == episode.uuid) {
                    if (loaded != null) {
                        state.copy(
                            isLoading = false,
                            hasTransientFailure = loaded.hasTransientFailure,
                            showNotes = loaded.showNotes,
                            chapters = loaded.chapters.ifEmpty { state.chapters },
                        )
                    } else {
                        state.copy(
                            isLoading = false,
                            hasTransientFailure = true,
                        )
                    }
                } else {
                    state
                }
            }
        }
    }

    fun seekToTimestampAndReturnToPlayer(positionMs: Long) {
        playerController.seekTo(positionMs)
        val pb = playerController.playbackStateFlow.value
        if (!pb.isPlaying && !pb.isBuffering) {
            playerController.play()
        }
        hasUserNavigated = true
        _overlayRoute.value = AppRoute.NowPlaying
    }

    // =========================================================================
    // Settings
    // =========================================================================

    fun setNightModeSetting(setting: NightModeSetting) {
        appPreferences.setNightModeSetting(setting)
    }

    fun setDarkAppIcon(darkIcon: Boolean) {
        appPreferences.setDarkAppIcon(darkIcon)
    }

    fun setLauncherIconStyle(style: LauncherIconStyle) {
        appPreferences.setLauncherIconStyle(style)
    }

    fun setNonEInkMode(enabled: Boolean) {
        appPreferences.setNonEInkMode(enabled)
    }

    fun setLightColorTheme(theme: LightColorTheme) {
        appPreferences.setLightColorTheme(theme)
    }

    fun setDarkColorTheme(theme: DarkColorTheme) {
        appPreferences.setDarkColorTheme(theme)
    }

    fun setUiFontSelection(selection: EInkFontSelection) {
        appPreferences.setUiFontSelection(selection)
    }

    fun setUiFontScalePercent(percent: Int) {
        appPreferences.setUiFontScalePercent(percent)
    }

    fun selectCustomFontFolder(treeUri: Uri) {
        val store = customFontStore ?: return
        viewModelScope.launch { store.selectFolder(treeUri) }
    }

    fun rescanCustomFontFolder() {
        val store = customFontStore ?: return
        viewModelScope.launch { store.rescanFolder() }
    }

    fun clearCustomFontFolder() {
        val store = customFontStore ?: return
        viewModelScope.launch { store.clearFolder() }
    }

    fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        appPreferences.setWifiOnlyDownloads(wifiOnly)
    }

    fun setKompaktPreviewMode(mode: KompaktPreviewMode) {
        appPreferences.setKompaktPreviewMode(mode)
    }

    fun setMuditaKompaktMode(enabled: Boolean) {
        appPreferences.setMuditaKompaktMode(enabled)
    }

    fun setMuditaDisplayMode(mode: MuditaDisplayMode) {
        appPreferences.setMuditaDisplayMode(mode)
    }

    fun refreshStorageStats() {
        viewModelScope.launch(ioDispatcher) {
            downloadController.refreshStorageStats()
        }
    }

    private fun resolveEpisodeDetailUiState(
        target: EpisodeDetailTarget?,
        notes: EpisodeDetailNotesState,
        media: EpisodeDetailRawMedia,
    ): EpisodeDetailUiState {
        if (target == null) return EpisodeDetailUiState()
        val base = target.candidate
        val activeUuid = media.playbackState.episodeUuid ?: media.nowPlaying?.uuid
        val isActiveEpisode = activeUuid == base.uuid
        val rawQueuedMatch = media.queue.firstOrNull { it.uuid == base.uuid }
        val rawFeedMatch = media.feed.firstOrNull { it.uuid == base.uuid }
        val detailMatch = media.podcastDetail.detail
            ?.takeIf { it.podcastUuid == base.podcastUuid }
            ?.episodes
            ?.firstOrNull { it.uuid == base.uuid }
        val isQueued = rawQueuedMatch != null

        val resolvedPodcastTitle = detailMatch?.podcastTitle?.takeIf { it.isNotBlank() }
            ?: rawQueuedMatch?.podcastTitle?.takeIf { it.isNotBlank() }
            ?: rawFeedMatch?.podcastTitle?.takeIf { it.isNotBlank() }
            ?: base.podcastTitle
        val resolvedTitle = detailMatch?.title?.takeIf { it.isNotBlank() }
            ?: rawQueuedMatch?.title?.takeIf { it.isNotBlank() }
            ?: rawFeedMatch?.title?.takeIf { it.isNotBlank() }
            ?: base.title
        val resolvedEnclosureUrl = detailMatch?.enclosureUrl?.takeIf { it.isNotBlank() }
            ?: rawQueuedMatch?.enclosureUrl?.takeIf { it.isNotBlank() }
            ?: rawFeedMatch?.enclosureUrl?.takeIf { it.isNotBlank() }
            ?: base.enclosureUrl
        val resolvedPublishedIso = detailMatch?.publishedIso?.takeIf { it.isNotBlank() }
            ?: rawQueuedMatch?.publishedIso?.takeIf { it.isNotBlank() }
            ?: rawFeedMatch?.publishedIso?.takeIf { it.isNotBlank() }
            ?: base.publishedIso
        val resolvedPublishedEpochMs = rawFeedMatch?.publishedEpochMs?.takeIf { it > 0L }
            ?: detailMatch?.publishedEpochMs?.takeIf { it > 0L }
            ?: target.publishedEpochMs.takeIf { it > 0L }
            ?: parsePublishedEpochMs(resolvedPublishedIso)
        val resolvedArtworkUrl = detailMatch?.artworkUrl
            ?: rawQueuedMatch?.artworkUrl
            ?: rawFeedMatch?.artworkUrl
            ?: base.artworkUrl

        val resolvedDurationSec = if (isActiveEpisode) {
            if (media.playbackState.episodeUuid == base.uuid && media.playbackState.durationMs > 0L) {
                media.playbackState.durationMs / 1000L
            } else {
                media.nowPlaying?.durationSec?.takeIf { it > 0L }
                    ?: rawQueuedMatch?.durationSec?.takeIf { it > 0L }
                    ?: rawFeedMatch?.durationSec?.takeIf { it > 0L }
                    ?: detailMatch?.durationSec?.takeIf { it > 0L }
                    ?: base.durationSec
            }
        } else {
            rawQueuedMatch?.durationSec?.takeIf { it > 0L }
                ?: rawFeedMatch?.durationSec?.takeIf { it > 0L }
                ?: detailMatch?.durationSec?.takeIf { it > 0L }
                ?: base.durationSec
        }

        val resolvedPlayedUpToMs = if (isActiveEpisode) {
            if (media.playbackState.episodeUuid == base.uuid) {
                media.playbackState.positionMs.coerceAtLeast(0L)
            } else {
                media.nowPlaying?.playedUpToMs
                    ?: rawQueuedMatch?.playedUpToMs
                    ?: rawFeedMatch?.playedUpToMs
                    ?: detailMatch?.playedUpToMs
                    ?: base.playedUpToMs
            }
        } else {
            rawQueuedMatch?.playedUpToMs
                ?: rawFeedMatch?.playedUpToMs
                ?: detailMatch?.playedUpToMs
                ?: base.playedUpToMs
        }

        val resolvedPlayingStatus = if (isActiveEpisode) {
            media.nowPlaying?.takeIf { it.uuid == base.uuid }?.playingStatus
                ?: rawQueuedMatch?.playingStatus
                ?: rawFeedMatch?.playingStatus
                ?: detailMatch?.playingStatus
                ?: base.playingStatus
        } else {
            rawQueuedMatch?.playingStatus
                ?: rawFeedMatch?.playingStatus
                ?: detailMatch?.playingStatus
                ?: base.playingStatus
        }

        val isPlaying = isActiveEpisode && (media.playbackState.isPlaying || media.playbackState.isBuffering)
        val matchingNotes = notes.takeIf { it.episodeUuid == base.uuid }

        return EpisodeDetailUiState(
            episodeUuid = base.uuid,
            podcastUuid = base.podcastUuid,
            podcastTitle = resolvedPodcastTitle,
            episodeTitle = resolvedTitle,
            publishedIso = resolvedPublishedIso,
            publishedEpochMs = resolvedPublishedEpochMs,
            durationSec = resolvedDurationSec,
            playedUpToMs = resolvedPlayedUpToMs,
            playingStatus = resolvedPlayingStatus,
            enclosureUrl = resolvedEnclosureUrl,
            artworkUrl = resolvedArtworkUrl,
            isQueued = isQueued,
            isActiveEpisode = isActiveEpisode,
            isPlaying = isPlaying,
            isLoadingNotes = matchingNotes?.isLoading ?: false,
            hasNotesTransientFailure = matchingNotes?.hasTransientFailure ?: false,
            showNotes = matchingNotes?.showNotes ?: ParsedShowNotes("", emptyList()),
            chapters = matchingNotes?.chapters ?: emptyList(),
        )
    }

    private fun resolveCandidateForEpisode(episodeUuid: String, podcastUuid: String): QueueCandidate? {
        syncCoordinator.queueFlow.value.firstOrNull { it.uuid == episodeUuid }?.let {
            return it.toQueueCandidate()
        }
        syncCoordinator.feedFlow.value.firstOrNull { it.uuid == episodeUuid }?.let {
            return it.toQueueCandidate()
        }
        syncCoordinator.feedBackfillStateFlow.value.revealedEpisodes.firstOrNull { it.uuid == episodeUuid }?.let {
            return it.toQueueCandidate()
        }
        _podcastDetailState.value.detail
            ?.takeIf { it.podcastUuid == podcastUuid }
            ?.episodes
            ?.firstOrNull { it.uuid == episodeUuid }
            ?.let { return it.toQueueCandidate() }
        return null
    }

    private fun resolveEpisodeForUuid(targetUuid: String): QueuedEpisodeEntity? {
        return syncCoordinator.queueFlow.value.firstOrNull { it.uuid == targetUuid }
            ?: syncCoordinator.nowPlayingFlow.value?.takeIf { it.uuid == targetUuid }
            ?: playerController.playbackStateFlow.value
                .takeIf { it.episodeUuid == targetUuid }
                ?.let { pb ->
                    QueuedEpisodeEntity(
                        uuid = targetUuid,
                        queuePosition = 0,
                        podcastUuid = pb.podcastUuid,
                        podcastTitle = pb.podcastTitle,
                        title = pb.episodeTitle,
                    )
                }
    }

    private fun currentActiveEpisode(): QueuedEpisodeEntity? {
        val activeUuid = playerController.playbackStateFlow.value.episodeUuid
            ?: syncCoordinator.nowPlayingFlow.value?.uuid
            ?: syncCoordinator.queueFlow.value.firstOrNull()?.uuid
            ?: return null
        return resolveEpisodeForUuid(activeUuid)
    }

    private fun normalizeNowPlayingForUi(episode: QueuedEpisodeEntity?): QueuedEpisodeEntity? =
        episode?.copy(
            playingStatus = 0,
            downloadStatus = DownloadStatus.PENDING,
            downloadProgressPct = 0,
            localAudioPath = null,
            playedUpToMs = 0L,
            localModifiedAtMs = 0L,
        )

    private fun normalizeQueueForUi(queue: List<QueuedEpisodeEntity>): List<QueuedEpisodeEntity> {
        if (queue.isEmpty()) return queue
        val head = queue[0]
        val normalizedHead = normalizeNowPlayingForUi(head)!!
        return if (normalizedHead != head) {
            if (queue.size == 1) listOf(normalizedHead) else listOf(normalizedHead) + queue.drop(1)
        } else {
            queue
        }
    }

    private fun normalizeFeedForUi(
        feed: List<FeedEpisodeEntity>,
        activeNowPlayingUuid: String?,
    ): List<FeedEpisodeEntity> {
        if (activeNowPlayingUuid == null || feed.isEmpty()) return feed
        var changed = false
        val mapped = feed.map { ep ->
            if (ep.uuid == activeNowPlayingUuid && (ep.playedUpToMs != 0L || ep.playingStatus != 0)) {
                changed = true
                ep.copy(playedUpToMs = 0L, playingStatus = 0)
            } else {
                ep
            }
        }
        return if (changed) mapped else feed
    }

    private fun normalizePodcastDetailForUi(
        detail: PodcastDetailData,
        activeNowPlayingUuid: String?,
        newestFirst: Boolean = isPodcastNewestFirst(detail.podcastUuid),
    ): PodcastDetailData {
        val targetSortOrder = if (newestFirst) {
            PodcastEpisodesSortOrder.DATE_NEWEST
        } else {
            PodcastEpisodesSortOrder.DATE_OLDEST
        }
        val normalizedEpisodes = if (activeNowPlayingUuid != null && detail.episodes.isNotEmpty()) {
            var changed = false
            val mapped = detail.episodes.map { ep ->
                if (ep.uuid == activeNowPlayingUuid && (ep.playedUpToMs != 0L || ep.playingStatus != 0)) {
                    changed = true
                    ep.copy(playedUpToMs = 0L, playingStatus = 0)
                } else {
                    ep
                }
            }
            if (changed) mapped else detail.episodes
        } else {
            detail.episodes
        }
        val sortedEpisodes = if (normalizedEpisodes.size > 1) {
            val comparator = if (newestFirst) {
                PODCAST_DETAIL_NEWEST_FIRST_COMPARATOR
            } else {
                PODCAST_DETAIL_OLDEST_FIRST_COMPARATOR
            }
            normalizedEpisodes.sortedWith(comparator)
        } else {
            normalizedEpisodes
        }
        return if (sortedEpisodes != detail.episodes || detail.sortOrder != targetSortOrder) {
            detail.copy(
                sortOrder = targetSortOrder,
                episodes = sortedEpisodes,
            )
        } else {
            detail
        }
    }

    companion object {
        private val PODCAST_DETAIL_NEWEST_FIRST_COMPARATOR: Comparator<PodcastDetailEpisode> =
            compareByDescending<PodcastDetailEpisode> { it.publishedEpochMs }.thenBy { it.uuid }
        private val PODCAST_DETAIL_OLDEST_FIRST_COMPARATOR: Comparator<PodcastDetailEpisode> =
            compareBy<PodcastDetailEpisode> { it.publishedEpochMs }.thenBy { it.uuid }
    }

    class Factory(
        private val creator: () -> PodcastsViewModel,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return creator() as T
        }

        companion object {
            fun fromContainer(container: AppContainer): ViewModelProvider.Factory =
                Factory {
                    val artworkRepository = container.artworkRepository
                    PodcastsViewModel(
                        authStore = container.authStore,
                        appPreferences = container.appPreferences,
                        syncCoordinator = container.syncCoordinator,
                        downloadController = container.downloadController,
                        chapterExtractor = container.chapterExtractor,
                        playerController = container.playerController,
                        cachedArtworkLookup = artworkRepository::peekCachedBitmapOrNull,
                        artworkLoader = { podcastUuid, fallbackUrl ->
                            artworkRepository.getArtworkBitmap(podcastUuid, fallbackUrl)
                        },
                        customFontStore = container.customFontStore,
                        networkMonitor = container.networkMonitor,
                        cachedThumbnailLookup = artworkRepository::peekCachedThumbnailOrNull,
                        thumbnailLoader = { podcastUuid, fallbackUrl ->
                            artworkRepository.getThumbnailBitmap(podcastUuid, fallbackUrl)
                        },
                        artworkVersionFlow = artworkRepository.artworkVersionFlow,
                        artworkRevalidator = { podcastUuid, fallbackUrl, force ->
                            artworkRepository.revalidateArtworkIfStale(
                                podcastUuid = podcastUuid,
                                fallbackUrl = fallbackUrl,
                                force = force,
                            )
                        },
                    )
                }
        }
    }
}
