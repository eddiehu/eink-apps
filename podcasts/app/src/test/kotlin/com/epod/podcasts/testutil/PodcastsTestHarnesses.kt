package com.epod.podcasts.testutil

import android.graphics.Bitmap
import com.epod.eink.system.NetworkState
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.eink.ui.font.CustomFontStore
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.playback.PlayerController
import com.epod.podcasts.ui.PodcastsViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import com.epod.podcasts.data.db.AppPreferences
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.PodcastCatalogEntity
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.QueueCandidate
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.media.ChapterExtractor
import com.epod.podcasts.data.media.EpisodeDownloadController
import com.epod.podcasts.data.media.MonochromeArtworkRepository
import com.epod.podcasts.data.media.StorageStats
import com.epod.podcasts.data.sync.PlaybackSyncBridge
import com.epod.podcasts.data.sync.SyncCoordinator

/**
 * Shared test harness for [SyncCoordinator] and downstream playback/feed tests.
 */
class SyncCoordinatorHarness(
    val dispatcher: TestDispatcher,
    val api: FakePocketCastsApi,
    val authStore: InMemoryAuthStore,
    val localStore: InMemoryPodcastLocalStore,
    val prefs: InMemoryAppPreferences,
    val downloads: FakeEpisodeDownloadController,
    val network: FakeNetworkMonitor,
    val bridge: RecordingPlaybackBridge,
    val coordinator: SyncCoordinator,
)

@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.createSyncCoordinatorHarness(
    prefs: InMemoryAppPreferences = InMemoryAppPreferences(),
    session: AuthSession? = AuthSession(
        "tok",
        "ref",
        "u@epod.dev",
        prefs.getSessionOwnerUserUuid() ?: "user-1",
    ),
    authStore: InMemoryAuthStore = InMemoryAuthStore(session),
    api: FakePocketCastsApi = FakePocketCastsApi(authStore),
    localStore: InMemoryPodcastLocalStore = InMemoryPodcastLocalStore(),
    localStoreForCoordinator: PodcastLocalStore = localStore,
    downloads: FakeEpisodeDownloadController = FakeEpisodeDownloadController(),
    downloadsForCoordinator: EpisodeDownloadController = downloads,
    network: FakeNetworkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
    bridge: RecordingPlaybackBridge = RecordingPlaybackBridge(),
    attachBridge: Boolean = true,
    artworkRepository: MonochromeArtworkRepository? = null,
    chapterExtractor: ChapterExtractor? = null,
    dispatcher: TestDispatcher = StandardTestDispatcher(testScheduler),
    clockMs: () -> Long = { System.currentTimeMillis() },
    localMutationMutex: Mutex = Mutex(),
    feedBackfillMaxPoolEpisodes: Int = SyncCoordinator.FEED_BACKFILL_MAX_POOL_EPISODES,
    feedBackfillPageSize: Int = SyncCoordinator.FEED_BACKFILL_PAGE_SIZE,
): SyncCoordinatorHarness {
    val coordinator = SyncCoordinator(
        api = api,
        authStore = authStore,
        localStore = localStoreForCoordinator,
        appPreferences = prefs,
        downloadController = downloadsForCoordinator,
        networkMonitor = network,
        scope = backgroundScope,
        artworkRepository = artworkRepository,
        chapterExtractor = chapterExtractor,
        ioDispatcher = dispatcher,
        clockMs = clockMs,
        localMutationMutex = localMutationMutex,
        feedBackfillMaxPoolEpisodes = feedBackfillMaxPoolEpisodes,
        feedBackfillPageSize = feedBackfillPageSize,
    )
    if (attachBridge) {
        coordinator.playbackBridge = bridge
    }
    return SyncCoordinatorHarness(
        dispatcher = dispatcher,
        api = api,
        authStore = authStore,
        localStore = localStore,
        prefs = prefs,
        downloads = downloads,
        network = network,
        bridge = bridge,
        coordinator = coordinator,
    )
}

class FakePlayerController(
    private val syncCoordinator: SyncCoordinator,
    private val appPreferences: AppPreferences,
    initialState: PlaybackState = PlaybackState(),
) : PlayerController, PlaybackSyncBridge {
    private val _state = MutableStateFlow(initialState)
    override val playbackStateFlow: StateFlow<PlaybackState> = _state.asStateFlow()
    var playCallCount = 0
    var playFeedEpisodeCallCount = 0

    init {
        syncCoordinator.playbackBridge = this
    }

    override fun play() {
        playCallCount++
        _state.update { it.copy(isPlaying = true) }
    }

    override fun pause() {
        _state.update { it.copy(isPlaying = false) }
    }

    override fun togglePlayPause() {
        _state.update { it.copy(isPlaying = !it.isPlaying) }
    }

    override fun seekTo(positionMs: Long) {
        _state.update { it.copy(positionMs = positionMs.coerceAtLeast(0L)) }
    }

    override fun seekRelative(deltaMs: Long) {
        _state.update { it.copy(positionMs = (it.positionMs + deltaMs).coerceAtLeast(0L)) }
    }

    override fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 3.0f)
        appPreferences.setPlaybackSpeed(clamped)
        _state.update { it.copy(playbackSpeed = clamped) }
    }

    override suspend fun readCurrentPositionMs(): Long = _state.value.positionMs

    override suspend fun playEpisode(episodeUuid: String) {
        syncCoordinator.playEpisode(episodeUuid)
    }

    override suspend fun playFeedEpisode(episode: FeedEpisodeEntity) {
        playFeedEpisodeCallCount++
        syncCoordinator.playFeedEpisode(episode)
    }

    override suspend fun playNext(episode: QueuedEpisodeEntity): Boolean =
        syncCoordinator.playNext(episode)

    override suspend fun playFeedEpisodeNext(episode: FeedEpisodeEntity): Boolean =
        syncCoordinator.playFeedEpisodeNext(episode)

    override suspend fun playLast(episode: QueuedEpisodeEntity): Boolean =
        syncCoordinator.playLast(episode)

    override suspend fun playFeedEpisodeLast(episode: FeedEpisodeEntity): Boolean =
        syncCoordinator.playFeedEpisodeLast(episode)

    override suspend fun playCandidateNow(candidate: QueueCandidate, startPositionMs: Long?): Boolean {
        playFeedEpisodeCallCount++
        return syncCoordinator.playCandidateNow(candidate, startPositionMs = startPositionMs)
    }

    override suspend fun playCandidateNext(candidate: QueueCandidate): Boolean =
        syncCoordinator.playCandidateNext(candidate)

    override suspend fun playCandidateLast(candidate: QueueCandidate): Boolean =
        syncCoordinator.playCandidateLast(candidate)

    override suspend fun markCandidatePlayed(candidate: QueueCandidate, autoPlayNext: Boolean): Boolean =
        syncCoordinator.markCandidatePlayed(candidate, autoPlayNext = autoPlayNext)

    override suspend fun markCandidateUnplayed(candidate: QueueCandidate): Boolean =
        syncCoordinator.markCandidateUnplayed(candidate)

    override suspend fun moveUpNextEpisodeBy(episodeUuid: String, delta: Int): Boolean =
        syncCoordinator.moveUpNextEpisodeBy(episodeUuid, delta)

    override suspend fun reorderUpNext(orderedTailUuids: List<String>, expectedHeadUuid: String?): Boolean =
        syncCoordinator.reorderUpNext(orderedTailUuids, expectedHeadUuid)

    override suspend fun removeFromUpNext(episodeUuid: String): Boolean =
        syncCoordinator.removeFromUpNext(episodeUuid)

    override suspend fun markCurrentPlayed(autoPlayNext: Boolean) {
        val uuid = _state.value.episodeUuid
            ?: syncCoordinator.queueFlow.value.firstOrNull()?.uuid
            ?: return
        syncCoordinator.markPlayedAndAdvance(uuid, autoPlayNext)
    }

    override fun isActivelyPlaying(episodeUuid: String): Boolean =
        _state.value.isPlaying && _state.value.episodeUuid == episodeUuid

    override suspend fun onActiveEpisodeChanged(
        episode: QueuedEpisodeEntity?,
        autoPlay: Boolean,
        flushOutgoing: Boolean,
        initialSeekPositionMs: Long?,
    ) {
        if (episode == null) {
            _state.value = PlaybackState()
        } else {
            _state.update {
                it.copy(
                    episodeUuid = episode.uuid,
                    podcastUuid = episode.podcastUuid,
                    podcastTitle = episode.podcastTitle,
                    episodeTitle = episode.title,
                    isPlaying = autoPlay,
                    positionMs = initialSeekPositionMs ?: episode.playedUpToMs,
                    durationMs = episode.durationSec * 1000L,
                )
            }
        }
    }

    override suspend fun onRemotePositionUpdated(
        episodeUuid: String,
        positionMs: Long,
        forceWhilePlaying: Boolean,
    ) = Unit
}

class PodcastsViewModelHarness(
    val vm: PodcastsViewModel,
    val api: FakePocketCastsApi,
    val player: FakePlayerController,
    val authStore: InMemoryAuthStore,
    val localStore: InMemoryPodcastLocalStore,
    val prefs: InMemoryAppPreferences,
    val downloads: FakeEpisodeDownloadController,
    val syncCoordinator: SyncCoordinator,
    val networkMonitor: FakeNetworkMonitor,
    val artworkVersionFlow: MutableStateFlow<Long>,
)

@OptIn(ExperimentalCoroutinesApi::class)
suspend fun TestScope.createPodcastsViewModelHarness(
    dispatcher: TestDispatcher,
    loggedIn: Boolean = true,
    session: AuthSession? = if (loggedIn) AuthSession("acc", "ref", "reader@example.com", "user-1") else null,
    initialQueue: List<QueuedEpisodeEntity> = emptyList(),
    cachedArtworkLookup: (String) -> Bitmap? = { null },
    artworkLoader: suspend (String, String?) -> Bitmap? = { _, _ -> null },
    cachedThumbnailLookup: (String) -> Bitmap? = { null },
    thumbnailLoader: suspend (String, String?) -> Bitmap? = { _, _ -> null },
    artworkVersionFlow: MutableStateFlow<Long> = MutableStateFlow(0L),
    artworkRevalidator: suspend (podcastUuid: String, fallbackUrl: String?, force: Boolean) -> Boolean = { _, _, _ -> false },
    prefs: InMemoryAppPreferences = InMemoryAppPreferences(),
    localStore: InMemoryPodcastLocalStore = InMemoryPodcastLocalStore(),
    customFontStore: CustomFontStore? = null,
    networkMonitor: FakeNetworkMonitor = FakeNetworkMonitor(),
    clockMs: () -> Long = { System.currentTimeMillis() },
    feedBackfillPageSize: Int = SyncCoordinator.FEED_BACKFILL_PAGE_SIZE,
): PodcastsViewModelHarness {
    val authStore = InMemoryAuthStore(session)
    if (initialQueue.isNotEmpty()) {
        localStore.replaceQueue(initialQueue)
    }
    val api = FakePocketCastsApi(authStore)
    val downloads = FakeEpisodeDownloadController(StorageStats(2, 4 * 1024 * 1024L))
    val syncCoordinator = SyncCoordinator(
        api = api,
        authStore = authStore,
        localStore = localStore,
        appPreferences = prefs,
        downloadController = downloads,
        networkMonitor = networkMonitor,
        scope = backgroundScope,
        ioDispatcher = dispatcher,
        clockMs = clockMs,
        feedBackfillPageSize = feedBackfillPageSize,
    )
    val head = initialQueue.firstOrNull()
    val player = FakePlayerController(
        syncCoordinator = syncCoordinator,
        appPreferences = prefs,
        initialState = if (head != null) {
            PlaybackState(
                episodeUuid = head.uuid,
                podcastUuid = head.podcastUuid,
                podcastTitle = head.podcastTitle,
                episodeTitle = head.title,
                isPlaying = true,
                durationMs = head.durationSec * 1000L,
            )
        } else {
            PlaybackState()
        },
    )
    val chapters = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = dispatcher)
    val vm = PodcastsViewModel(
        authStore = authStore,
        appPreferences = prefs,
        syncCoordinator = syncCoordinator,
        downloadController = downloads,
        chapterExtractor = chapters,
        playerController = player,
        cachedArtworkLookup = cachedArtworkLookup,
        artworkLoader = artworkLoader,
        ioDispatcher = dispatcher,
        defaultDispatcher = dispatcher,
        customFontStore = customFontStore,
        networkMonitor = networkMonitor,
        cachedThumbnailLookup = cachedThumbnailLookup,
        thumbnailLoader = thumbnailLoader,
        artworkVersionFlow = artworkVersionFlow,
        artworkRevalidator = artworkRevalidator,
    )
    return PodcastsViewModelHarness(
        vm = vm,
        api = api,
        player = player,
        authStore = authStore,
        localStore = localStore,
        prefs = prefs,
        downloads = downloads,
        syncCoordinator = syncCoordinator,
        networkMonitor = networkMonitor,
        artworkVersionFlow = artworkVersionFlow,
    )
}
