package com.epod.podcasts.testutil

import androidx.media3.common.C
import androidx.media3.common.Player
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.ConditionalFetchResult
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.EpisodeSyncRequest
import com.epod.podcasts.api.NewReleaseEpisodeDto
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.PodcastEpisodesResponse
import com.epod.podcasts.api.PodcastIndexChapterDto
import com.epod.podcasts.api.ShowNotesResponse
import com.epod.podcasts.api.UpNextSyncRequest
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.api.UserPodcastDto
import com.epod.podcasts.api.UserPodcastEpisodeDto
import com.epod.podcasts.data.AppPreferences
import com.epod.podcasts.data.ArtworkCacheMetaEntity
import com.epod.podcasts.data.ChapterEntity
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.EpisodeDownloadController
import com.epod.podcasts.data.EpisodeShowNotesEntity
import com.epod.podcasts.data.FEED_REVERSE_CHRONO_COMPARATOR
import com.epod.podcasts.data.FeedEpisodeEntity
import com.epod.podcasts.data.MAX_PERSISTED_EPISODES_PER_SHOW
import com.epod.podcasts.data.OutboxActionType
import com.epod.podcasts.data.PODCAST_EPISODE_REVERSE_CHRONO_COMPARATOR
import com.epod.podcasts.data.PlaybackSyncBridge
import com.epod.podcasts.data.PodcastCatalogEntity
import com.epod.podcasts.data.PodcastEpisodeEntity
import com.epod.podcasts.data.PodcastLocalStore
import com.epod.podcasts.data.PodcastsLayoutMode
import com.epod.podcasts.data.PodcastsSortOrder
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.ShowNotesParser
import com.epod.podcasts.data.StorageStats
import com.epod.podcasts.data.SubscribedPodcastEntity
import com.epod.podcasts.data.SyncOutboxEntity
import com.epod.podcasts.data.parsePublishedEpochMs
import com.epod.podcasts.playback.MediaPlayerAdapter
import com.epod.podcasts.playback.PlayerMediaRequest
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent

@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.drainTasks() {
    runCurrent()
    advanceUntilIdle()
    runCurrent()
}

open class FakePocketCastsApi(
    private val authStore: AuthStore? = null,
) : PocketCastsApi {
    val upNextRequests = mutableListOf<UpNextSyncRequest>()
    val episodeProgressRequests = mutableListOf<EpisodeSyncRequest>()
    val userEpisodesCalls = mutableListOf<String>()
    val metadataCalls = mutableListOf<Pair<String, String?>>()
    val conditionalMetadataCalls = mutableListOf<Triple<String, String?, String?>>()
    val conditionalRawBytesCalls = mutableListOf<Triple<String, String?, String?>>()
    var newReleasesCallCount = 0
    var subscribedPodcastsCallCount = 0
    var showNotesCallCount = 0
    var chaptersJsonCallCount = 0
    var rawBytesCallCount = 0

    var loginHandler: suspend (email: String, password: String) -> AuthSession = { email, _ ->
        AuthSession("token", "refresh", email, "user-1").also { session ->
            authStore?.saveSession(session)
        }
    }

    var onSyncUpNext: suspend (UpNextSyncRequest) -> UpNextSyncResult = {
        UpNextSyncResult.NotModified
    }

    var onUpdateEpisodeProgress: suspend (EpisodeSyncRequest) -> Unit = {}

    var userEpisodesByPodcast: MutableMap<String, List<UserPodcastEpisodeDto>> = mutableMapOf()
    var userEpisodesResponseByPodcast: MutableMap<String, PodcastEpisodesResponse> = mutableMapOf()
    var onFetchUserPodcastEpisodes: (suspend (String) -> List<UserPodcastEpisodeDto>)? = null
    var onFetchUserPodcastEpisodesResponse: (suspend (String) -> PodcastEpisodesResponse?)? = null

    var newReleases: List<NewReleaseEpisodeDto> = emptyList()
    var onFetchNewReleases: (suspend () -> List<NewReleaseEpisodeDto>)? = null

    var subscribedPodcasts: List<UserPodcastDto> = emptyList()
    var onFetchSubscribedPodcasts: (suspend () -> List<UserPodcastDto>)? = null

    var podcastMetadataByUuid: MutableMap<String, PodcastCacheInfoDto> = mutableMapOf()
    var onFetchPodcastMetadata: (suspend (podcastUuid: String, episodeUuid: String?) -> PodcastCacheInfoDto?)? = null
    var onFetchPodcastMetadataConditional: (suspend (podcastUuid: String, etag: String?, lastModified: String?) -> ConditionalFetchResult<PodcastCacheInfoDto>?)? = null

    var showNotesResponse: ShowNotesResponse? = null
    var onFetchPodcastShowNotes: (suspend (String) -> ShowNotesResponse?)? = null

    var chaptersJsonList: List<PodcastIndexChapterDto> = emptyList()
    var onFetchChaptersJson: (suspend (String) -> List<PodcastIndexChapterDto>)? = null

    var onFetchRawBytes: suspend (String) -> ByteArray = { ByteArray(0) }
    var onFetchRawBytesConditional: (suspend (url: String, etag: String?, lastModified: String?) -> ConditionalFetchResult<ByteArray>)? = null

    override suspend fun login(email: String, password: String): AuthSession {
        return loginHandler(email, password)
    }

    override suspend fun syncUpNext(request: UpNextSyncRequest): UpNextSyncResult {
        upNextRequests.add(request)
        return onSyncUpNext(request)
    }

    override suspend fun updateEpisodeProgress(request: EpisodeSyncRequest) {
        episodeProgressRequests.add(request)
        onUpdateEpisodeProgress(request)
    }

    override suspend fun fetchUserPodcastEpisodes(podcastUuid: String): List<UserPodcastEpisodeDto> {
        userEpisodesCalls.add(podcastUuid)
        onFetchUserPodcastEpisodes?.let { return it(podcastUuid) }
        return userEpisodesResponseByPodcast[podcastUuid]?.episodes
            ?: userEpisodesByPodcast[podcastUuid].orEmpty()
    }

    override suspend fun fetchUserPodcastEpisodesResponse(podcastUuid: String): PodcastEpisodesResponse? {
        userEpisodesCalls.add(podcastUuid)
        onFetchUserPodcastEpisodesResponse?.let { return it(podcastUuid) }
        userEpisodesResponseByPodcast[podcastUuid]?.let { return it }
        onFetchUserPodcastEpisodes?.let { return PodcastEpisodesResponse(episodes = it(podcastUuid)) }
        return PodcastEpisodesResponse(episodes = userEpisodesByPodcast[podcastUuid].orEmpty())
    }

    override suspend fun fetchNewReleases(): List<NewReleaseEpisodeDto> {
        newReleasesCallCount++
        onFetchNewReleases?.let { return it() }
        return newReleases
    }

    override suspend fun fetchSubscribedPodcasts(): List<UserPodcastDto> {
        subscribedPodcastsCallCount++
        onFetchSubscribedPodcasts?.let { return it() }
        return subscribedPodcasts
    }

    override suspend fun fetchPodcastMetadata(
        podcastUuid: String,
        episodeUuid: String?,
    ): PodcastCacheInfoDto? {
        metadataCalls.add(podcastUuid to episodeUuid)
        onFetchPodcastMetadata?.let { return it(podcastUuid, episodeUuid) }
        return podcastMetadataByUuid[podcastUuid]
    }

    override suspend fun fetchPodcastMetadataConditional(
        podcastUuid: String,
        etag: String?,
        lastModified: String?,
    ): ConditionalFetchResult<PodcastCacheInfoDto>? {
        conditionalMetadataCalls.add(Triple(podcastUuid, etag, lastModified))
        onFetchPodcastMetadataConditional?.let { handler ->
            metadataCalls.add(podcastUuid to null)
            return handler(podcastUuid, etag, lastModified)
        }
        return fetchPodcastMetadata(podcastUuid, null)?.let { ConditionalFetchResult.Modified(it) }
    }

    override suspend fun fetchPodcastShowNotes(podcastUuid: String): ShowNotesResponse? {
        showNotesCallCount++
        onFetchPodcastShowNotes?.let { return it(podcastUuid) }
        return showNotesResponse
    }

    override suspend fun fetchChaptersJson(chaptersUrl: String): List<PodcastIndexChapterDto> {
        chaptersJsonCallCount++
        onFetchChaptersJson?.let { return it(chaptersUrl) }
        return chaptersJsonList
    }

    override suspend fun fetchRawBytes(url: String): ByteArray {
        rawBytesCallCount++
        return onFetchRawBytes(url)
    }

    override suspend fun fetchRawBytesConditional(
        url: String,
        etag: String?,
        lastModified: String?,
    ): ConditionalFetchResult<ByteArray> {
        conditionalRawBytesCalls.add(Triple(url, etag, lastModified))
        onFetchRawBytesConditional?.let { handler ->
            rawBytesCallCount++
            return handler(url, etag, lastModified)
        }
        return ConditionalFetchResult.Modified(fetchRawBytes(url))
    }

    override fun podcastArtworkUrl(podcastUuid: String, size: Int): String =
        "https://static.pocketcasts.com/discover/images/webp/$size/$podcastUuid.webp"
}

class FakeEpisodeDownloadController(
    initialStats: StorageStats = StorageStats(0, 0L),
) : EpisodeDownloadController {
    private val _storageStatsFlow = MutableStateFlow(initialStats)
    override val storageStatsFlow: StateFlow<StorageStats> = _storageStatsFlow.asStateFlow()

    val deletedEpisodeUuids = mutableListOf<String>()
    val invalidatedCorruptUuids = mutableListOf<String>()
    val reconciledQueues = mutableListOf<List<String>>()
    val localFilesByUuid = mutableMapOf<String, File>()
    var deleteAllCalls = 0

    override suspend fun reconcileWithQueue(queue: List<QueuedEpisodeEntity>) {
        reconciledQueues.add(queue.map { it.uuid })
    }

    override suspend fun deleteEpisodeFiles(episodeUuid: String) {
        deletedEpisodeUuids.add(episodeUuid)
        localFilesByUuid.remove(episodeUuid)
    }

    override suspend fun invalidateCorruptLocalAudio(episodeUuid: String) {
        invalidatedCorruptUuids.add(episodeUuid)
        localFilesByUuid.remove(episodeUuid)?.delete()
    }

    override suspend fun deleteAllDownloads() {
        deleteAllCalls++
        deletedEpisodeUuids.add("*ALL*")
        localFilesByUuid.clear()
        _storageStatsFlow.value = StorageStats(0, 0L)
    }

    override fun getLocalAudioFileIfReady(episodeUuid: String): File? {
        return localFilesByUuid[episodeUuid]?.takeIf { it.exists() && it.length() > 0L }
    }

    override fun refreshStorageStats(): StorageStats = _storageStatsFlow.value
}

class RecordingPlaybackBridge : PlaybackSyncBridge {
    var activelyPlayingUuid: String? = null
    val activeChanges = mutableListOf<Pair<String?, Boolean>>()
    val activeChangesWithSeek = mutableListOf<Triple<String?, Boolean, Long?>>()
    val remoteSeeks = mutableListOf<Pair<String, Long>>()
    val remoteSeeksWithForce = mutableListOf<Triple<String, Long, Boolean>>()
    val flushedForUuid = mutableListOf<String?>()

    override fun isActivelyPlaying(episodeUuid: String): Boolean =
        activelyPlayingUuid == episodeUuid

    override suspend fun flushActiveEpisodeProgress(onlyIfLoadedUuid: String?) {
        flushedForUuid.add(onlyIfLoadedUuid)
    }

    override suspend fun onActiveEpisodeChanged(
        episode: QueuedEpisodeEntity?,
        autoPlay: Boolean,
        flushOutgoing: Boolean,
        initialSeekPositionMs: Long?,
    ) {
        activeChanges.add(episode?.uuid to autoPlay)
        activeChangesWithSeek.add(Triple(episode?.uuid, autoPlay, initialSeekPositionMs))
        activelyPlayingUuid = if (autoPlay) episode?.uuid else null
    }

    override suspend fun onRemotePositionUpdated(
        episodeUuid: String,
        positionMs: Long,
        forceWhilePlaying: Boolean,
    ) {
        remoteSeeks.add(episodeUuid to positionMs)
        remoteSeeksWithForce.add(Triple(episodeUuid, positionMs, forceWhilePlaying))
    }
}

internal class FakeMediaPlayerAdapter(
    var autoReadyOnPrepare: Boolean = true,
) : MediaPlayerAdapter {
    private var listener: MediaPlayerAdapter.Listener? = null
    override var playWhenReady: Boolean = false
        private set

    var currentItem: PlayerMediaRequest? = null
        private set

    override var isPlaying: Boolean = false
        private set

    override var playbackState: Int = Player.STATE_IDLE
        private set

    override var currentPositionMs: Long = 0L

    override var durationMs: Long = C.TIME_UNSET

    override var playbackSpeed: Float = 1.0f
        private set

    var wakeMode: Int = C.WAKE_MODE_LOCAL
        private set

    override val mediaItemCount: Int
        get() = if (currentItem != null) 1 else 0

    var prepareCallCount: Int = 0
        private set

    var metadataUpdateCount: Int = 0
        private set

    var released: Boolean = false
        private set

    override fun setListener(listener: MediaPlayerAdapter.Listener?) {
        this.listener = listener
    }

    override fun setPlaybackSpeed(speed: Float) {
        playbackSpeed = speed
    }

    override fun setWakeMode(wakeMode: Int) {
        this.wakeMode = wakeMode
    }

    override fun setMediaItem(item: PlayerMediaRequest, startPositionMs: Long) {
        currentItem = item
        currentPositionMs = startPositionMs
    }

    override fun updateMediaMetadata(item: PlayerMediaRequest) {
        if (currentItem?.mediaId == item.mediaId) {
            currentItem = item
            metadataUpdateCount++
        }
    }

    override fun prepare() {
        if (currentItem == null) return
        prepareCallCount++
        playbackState = if (autoReadyOnPrepare) Player.STATE_READY else Player.STATE_BUFFERING
        listener?.onPlaybackStateChanged(playbackState)
        updateIsPlaying()
    }

    override fun play() {
        playWhenReady = true
        updateIsPlaying()
    }

    override fun pause() {
        playWhenReady = false
        updateIsPlaying()
    }

    override fun stop() {
        playWhenReady = false
        val wasPlaying = isPlaying
        isPlaying = false
        playbackState = Player.STATE_IDLE
        if (wasPlaying) {
            listener?.onIsPlayingChanged(false)
        }
        listener?.onPlaybackStateChanged(Player.STATE_IDLE)
    }

    override fun clearMediaItems() {
        currentItem = null
        currentPositionMs = 0L
    }

    override fun seekTo(positionMs: Long) {
        currentPositionMs = positionMs
    }

    fun simulateExternalSeek(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        currentPositionMs = clamped
        listener?.onExternalPositionDiscontinuity(clamped)
    }

    override fun release() {
        released = true
        listener = null
    }

    fun simulateError(message: String) {
        playWhenReady = false
        val wasPlaying = isPlaying
        isPlaying = false
        playbackState = Player.STATE_IDLE
        if (wasPlaying) {
            listener?.onIsPlayingChanged(false)
        }
        listener?.onPlayerError(message)
    }

    fun simulateBuffering() {
        playbackState = Player.STATE_BUFFERING
        listener?.onPlaybackStateChanged(Player.STATE_BUFFERING)
        updateIsPlaying()
    }

    fun simulateReady() {
        playbackState = Player.STATE_READY
        listener?.onPlaybackStateChanged(Player.STATE_READY)
        updateIsPlaying()
    }

    fun simulatePlaybackEnded() {
        playWhenReady = false
        val wasPlaying = isPlaying
        isPlaying = false
        playbackState = Player.STATE_ENDED
        if (wasPlaying) {
            listener?.onIsPlayingChanged(false)
        }
        listener?.onPlaybackStateChanged(Player.STATE_ENDED)
    }

    private fun updateIsPlaying() {
        val shouldPlay = playWhenReady &&
            currentItem != null &&
            playbackState == Player.STATE_READY
        if (shouldPlay != isPlaying) {
            isPlaying = shouldPlay
            listener?.onIsPlayingChanged(shouldPlay)
        }
    }
}

fun makeQueuedEpisode(
    uuid: String,
    pos: Int,
    podcastUuid: String = "pod-1",
    podcastTitle: String = "History Pod",
    title: String = "Episode $uuid",
    enclosureUrl: String = "https://cdn.example.com/$uuid.mp3",
    durationSec: Long = 1800L,
    playedUpToMs: Long = 0L,
    downloadStatus: DownloadStatus = DownloadStatus.PENDING,
): QueuedEpisodeEntity = QueuedEpisodeEntity(
    uuid = uuid,
    queuePosition = pos,
    podcastUuid = podcastUuid,
    podcastTitle = podcastTitle,
    title = title,
    enclosureUrl = enclosureUrl,
    publishedIso = "2026-01-01T00:00:00Z",
    durationSec = durationSec,
    playedUpToMs = playedUpToMs,
    downloadStatus = downloadStatus,
)

fun makeFeedEpisode(
    uuid: String,
    podcastUuid: String = "pod-1",
    podcastTitle: String = "History Pod",
    title: String = "Feed Episode $uuid",
    enclosureUrl: String = "https://cdn.example.com/$uuid.mp3",
    publishedIso: String = "2026-12-03T12:00:00Z",
    publishedEpochMs: Long = parsePublishedEpochMs(publishedIso),
    durationSec: Long = 1800L,
    playedUpToMs: Long = 0L,
    playingStatus: Int = EpisodePlayingStatus.NOT_PLAYED.code,
    isArchived: Boolean = false,
): FeedEpisodeEntity = FeedEpisodeEntity(
    uuid = uuid,
    podcastUuid = podcastUuid,
    podcastTitle = podcastTitle,
    title = title,
    enclosureUrl = enclosureUrl,
    publishedIso = publishedIso,
    publishedEpochMs = publishedEpochMs,
    durationSec = durationSec,
    playedUpToMs = playedUpToMs,
    playingStatus = playingStatus,
    isArchived = isArchived,
    artworkUrl = podcastUuid.takeIf { it.isNotBlank() }?.let {
        "https://static.pocketcasts.com/discover/images/webp/480/$it.webp"
    },
)

class InMemoryAuthStore(initial: AuthSession? = null) : AuthStore {
    private val _sessionFlow = MutableStateFlow(initial)
    @Volatile
    private var _sessionEpoch: Long = if (initial != null) 1L else 0L

    override val sessionFlow: StateFlow<AuthSession?> = _sessionFlow.asStateFlow()

    override val currentSession: AuthSession?
        get() = _sessionFlow.value

    override val sessionEpoch: Long
        get() = _sessionEpoch

    @Synchronized
    override fun currentSessionWithEpoch(): Pair<AuthSession?, Long> =
        _sessionFlow.value to _sessionEpoch

    @Synchronized
    override fun saveSession(session: AuthSession) {
        _sessionEpoch++
        _sessionFlow.value = session
    }

    @Synchronized
    override fun updateRefreshedSession(expectedEpoch: Long, session: AuthSession): Boolean {
        if (_sessionEpoch != expectedEpoch || _sessionFlow.value == null) return false
        _sessionFlow.value = session
        return true
    }

    @Synchronized
    override fun clearIfEpochMatches(expectedEpoch: Long): Boolean {
        if (_sessionEpoch != expectedEpoch) return false
        clear()
        return true
    }

    @Synchronized
    override fun clear() {
        _sessionEpoch++
        _sessionFlow.value = null
    }
}

class InMemoryAppPreferences(
    nightModeSetting: NightModeSetting = NightModeSetting.AUTO,
    darkAppIcon: Boolean = false,
    launcherIconStyle: LauncherIconStyle = if (darkAppIcon) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE,
    nonEInkMode: Boolean = false,
    lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    uiFontSelection: EInkFontSelection = EInkFontSelection(),
    uiFontScalePercent: Int = EInkUiFontScale.DEFAULT_PERCENT,
    wifiOnlyDownloads: Boolean = true,
    playbackSpeed: Float = 1.0f,
    override var upNextServerModified: Long = 0L,
    override var lastLocalInteractionEpochMs: Long = 0L,
    lastSyncEpochMs: Long? = null,
    kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
    muditaKompaktMode: Boolean = false,
    muditaDisplayMode: MuditaDisplayMode = MuditaDisplayMode.DEFAULT,
    podcastsLayoutMode: PodcastsLayoutMode = PodcastsLayoutMode.GRID_3,
    podcastsSortOrder: PodcastsSortOrder = PodcastsSortOrder.ALPHABETICAL,
    podcastsShowTitles: Boolean = true,
    sessionOwnerUserUuid: String? = null,
) : AppPreferences {
    @Volatile
    private var sessionOwnerUuid: String? = sessionOwnerUserUuid?.takeIf { it.isNotBlank() }

    private val _nightModeSettingFlow = MutableStateFlow(nightModeSetting)
    private val _launcherIconStyleFlow = MutableStateFlow(launcherIconStyle)
    private val _darkAppIconFlow = MutableStateFlow(launcherIconStyle == LauncherIconStyle.BLACK)
    private val _nonEInkModeFlow = MutableStateFlow(nonEInkMode)
    private val _lightColorThemeFlow = MutableStateFlow(lightColorTheme)
    private val _darkColorThemeFlow = MutableStateFlow(darkColorTheme)
    private val _uiFontSelectionFlow = MutableStateFlow(uiFontSelection)
    private val _uiFontScalePercentFlow = MutableStateFlow(EInkUiFontScale.normalizePercent(uiFontScalePercent))
    private val _wifiOnlyDownloadsFlow = MutableStateFlow(wifiOnlyDownloads)
    private val _playbackSpeedFlow = MutableStateFlow(playbackSpeed.coerceIn(0.5f, 3.0f))
    private val _lastSyncEpochMsFlow = MutableStateFlow(lastSyncEpochMs)
    private val _kompaktPreviewModeFlow = MutableStateFlow(kompaktPreviewMode)
    private val _muditaKompaktModeFlow = MutableStateFlow(muditaKompaktMode)
    private val _muditaDisplayModeFlow = MutableStateFlow(muditaDisplayMode)
    private val _podcastsLayoutModeFlow = MutableStateFlow(podcastsLayoutMode)
    private val _podcastsSortOrderFlow = MutableStateFlow(podcastsSortOrder)
    private val _podcastsShowTitlesFlow = MutableStateFlow(podcastsShowTitles)

    override val nightModeSettingFlow: StateFlow<NightModeSetting> = _nightModeSettingFlow.asStateFlow()
    override val darkAppIconFlow: StateFlow<Boolean> = _darkAppIconFlow.asStateFlow()
    override val launcherIconStyleFlow: StateFlow<LauncherIconStyle> = _launcherIconStyleFlow.asStateFlow()
    override val nonEInkModeFlow: StateFlow<Boolean> = _nonEInkModeFlow.asStateFlow()
    override val lightColorThemeFlow: StateFlow<LightColorTheme> = _lightColorThemeFlow.asStateFlow()
    override val darkColorThemeFlow: StateFlow<DarkColorTheme> = _darkColorThemeFlow.asStateFlow()
    override val uiFontSelectionFlow: StateFlow<EInkFontSelection> = _uiFontSelectionFlow.asStateFlow()
    override val uiFontScalePercentFlow: StateFlow<Int> = _uiFontScalePercentFlow.asStateFlow()
    override val wifiOnlyDownloadsFlow: StateFlow<Boolean> = _wifiOnlyDownloadsFlow.asStateFlow()
    override val playbackSpeedFlow: StateFlow<Float> = _playbackSpeedFlow.asStateFlow()
    override val lastSyncEpochMsFlow: StateFlow<Long?> = _lastSyncEpochMsFlow.asStateFlow()
    override val kompaktPreviewModeFlow: StateFlow<KompaktPreviewMode> =
        _kompaktPreviewModeFlow.asStateFlow()
    override val muditaKompaktModeFlow: StateFlow<Boolean> =
        _muditaKompaktModeFlow.asStateFlow()
    override val muditaDisplayModeFlow: StateFlow<MuditaDisplayMode> =
        _muditaDisplayModeFlow.asStateFlow()
    override val podcastsLayoutModeFlow: StateFlow<PodcastsLayoutMode> =
        _podcastsLayoutModeFlow.asStateFlow()
    override val podcastsSortOrderFlow: StateFlow<PodcastsSortOrder> =
        _podcastsSortOrderFlow.asStateFlow()
    override val podcastsShowTitlesFlow: StateFlow<Boolean> =
        _podcastsShowTitlesFlow.asStateFlow()

    override fun getSessionOwnerUserUuid(): String? = sessionOwnerUuid

    override fun setSessionOwnerUserUuid(uuid: String?) {
        sessionOwnerUuid = uuid?.takeIf { it.isNotBlank() }
    }

    override fun setNightModeSetting(setting: NightModeSetting) {
        _nightModeSettingFlow.value = setting
    }

    override fun setDarkAppIcon(darkIcon: Boolean) {
        setLauncherIconStyle(if (darkIcon) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE)
    }

    override fun setLauncherIconStyle(style: LauncherIconStyle) {
        _launcherIconStyleFlow.value = style
        _darkAppIconFlow.value = style == LauncherIconStyle.BLACK
    }

    override fun setNonEInkMode(enabled: Boolean) {
        _nonEInkModeFlow.value = enabled
    }

    override fun setLightColorTheme(theme: LightColorTheme) {
        _lightColorThemeFlow.value = theme
    }

    override fun setDarkColorTheme(theme: DarkColorTheme) {
        _darkColorThemeFlow.value = theme
    }

    override fun setUiFontSelection(selection: EInkFontSelection) {
        _uiFontSelectionFlow.value = selection.normalized(EInkFontCatalog.DEFAULT_UI_FONT_ID)
    }

    override fun setUiFontScalePercent(percent: Int) {
        _uiFontScalePercentFlow.value = EInkUiFontScale.normalizePercent(percent)
    }

    override fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        _wifiOnlyDownloadsFlow.value = wifiOnly
    }

    override fun setPlaybackSpeed(speed: Float) {
        _playbackSpeedFlow.value = speed.coerceIn(0.5f, 3.0f)
    }

    override fun setLastSyncEpochMs(epochMs: Long?) {
        _lastSyncEpochMsFlow.value = epochMs
    }

    override fun setKompaktPreviewMode(mode: KompaktPreviewMode) {
        _kompaktPreviewModeFlow.value = mode
    }

    override fun setMuditaKompaktMode(enabled: Boolean) {
        _muditaKompaktModeFlow.value = enabled
    }

    override fun setMuditaDisplayMode(mode: MuditaDisplayMode) {
        _muditaDisplayModeFlow.value = mode
    }

    override fun setPodcastsLayoutMode(mode: PodcastsLayoutMode) {
        _podcastsLayoutModeFlow.value = mode
    }

    override fun setPodcastsSortOrder(order: PodcastsSortOrder) {
        _podcastsSortOrderFlow.value = order
    }

    override fun setPodcastsShowTitles(show: Boolean) {
        _podcastsShowTitlesFlow.value = show
    }

    override fun resetSyncState() {
        upNextServerModified = 0L
        lastLocalInteractionEpochMs = 0L
        _lastSyncEpochMsFlow.value = null
    }
}

class InMemoryPodcastLocalStore : PodcastLocalStore {
    private val mutex = Mutex()
    private val queueState = MutableStateFlow<List<QueuedEpisodeEntity>>(emptyList())
    private val feedState = MutableStateFlow<List<FeedEpisodeEntity>>(emptyList())
    private val subscribedPodcastsState = MutableStateFlow<List<SubscribedPodcastEntity>>(emptyList())
    private val outboxState = MutableStateFlow<List<SyncOutboxEntity>>(emptyList())
    private val chaptersState = MutableStateFlow<Map<String, List<ChapterEntity>>>(emptyMap())
    private val showNotesMap = LinkedHashMap<String, EpisodeShowNotesEntity>()
    private val podcastCatalogsMap = LinkedHashMap<String, PodcastCatalogEntity>()
    private val podcastEpisodesMap = LinkedHashMap<String, PodcastEpisodeEntity>()
    private val artworkCacheMetaMap = LinkedHashMap<String, ArtworkCacheMetaEntity>()
    private var nextOutboxId = 1L
    var transactionCount: Int = 0
        private set

    override suspend fun <T> withTransaction(block: suspend () -> T): T {
        transactionCount++
        return block()
    }

    override fun observeQueue(): Flow<List<QueuedEpisodeEntity>> = queueState

    override suspend fun getQueue(): List<QueuedEpisodeEntity> = mutex.withLock {
        queueState.value.sortedBy { it.queuePosition }
    }

    override suspend fun getEpisode(uuid: String): QueuedEpisodeEntity? = mutex.withLock {
        queueState.value.firstOrNull { it.uuid == uuid }
    }

    override suspend fun replaceQueue(episodes: List<QueuedEpisodeEntity>) = mutex.withLock {
        val normalized = episodes.mapIndexed { idx, ep -> ep.copy(queuePosition = idx) }
        if (queueState.value != normalized) {
            queueState.value = normalized
        }
    }

    override suspend fun upsertEpisode(episode: QueuedEpisodeEntity) = mutex.withLock {
        val current = queueState.value.toMutableList()
        val existingIdx = current.indexOfFirst { it.uuid == episode.uuid }
        if (existingIdx >= 0) {
            current[existingIdx] = episode
        } else {
            current.add(episode)
        }
        queueState.value = current.sortedBy { it.queuePosition }
    }

    override suspend fun recordPlaybackProgressTransaction(
        uuid: String,
        positionMs: Long,
        durationMs: Long,
        modifiedAtMs: Long,
    ) = mutex.withLock {
        val existing = queueState.value.firstOrNull { it.uuid == uuid } ?: return@withLock
        val clampedPosMs = positionMs.coerceAtLeast(0L)
        val durationSec = if (durationMs > 0L) durationMs / 1000L else existing.durationSec
        val status = if (clampedPosMs > 0L) {
            EpisodePlayingStatus.IN_PROGRESS.code
        } else {
            existing.playingStatus
        }
        val isNoOpProgress = clampedPosMs == 0L &&
            existing.playedUpToMs == 0L &&
            existing.playingStatus == EpisodePlayingStatus.NOT_PLAYED.code &&
            durationSec == existing.durationSec
        if (isNoOpProgress) {
            return@withLock
        }
        queueState.value = queueState.value.map { ep ->
            if (ep.uuid == uuid) {
                ep.copy(
                    playedUpToMs = clampedPosMs,
                    durationSec = durationSec,
                    playingStatus = status,
                    localModifiedAtMs = modifiedAtMs,
                )
            } else {
                ep
            }
        }
        feedState.value = feedState.value.map { ep ->
            if (ep.uuid == uuid) {
                ep.copy(
                    playedUpToMs = clampedPosMs,
                    durationSec = if (durationSec > 0L) durationSec else ep.durationSec,
                    playingStatus = status,
                )
            } else {
                ep
            }
        }
        podcastEpisodesMap[uuid]?.let { existingCatalogEp ->
            podcastEpisodesMap[uuid] = existingCatalogEp.copy(
                playedUpToMs = clampedPosMs,
                durationSec = if (durationSec > 0L) durationSec else existingCatalogEp.durationSec,
                playingStatus = status,
            )
        }
        val assigned = SyncOutboxEntity(
            id = nextOutboxId++,
            type = OutboxActionType.EPISODE_PROGRESS,
            episodeUuid = uuid,
            podcastUuid = existing.podcastUuid,
            title = existing.title,
            enclosureUrl = existing.enclosureUrl,
            publishedIso = existing.publishedIso,
            positionSec = clampedPosMs / 1000L,
            durationSec = durationSec,
            playingStatus = status,
            clientModifiedMs = modifiedAtMs,
        )
        outboxState.value = (
            outboxState.value.filterNot {
                it.episodeUuid == uuid &&
                    (it.type == OutboxActionType.EPISODE_PROGRESS || it.type == OutboxActionType.EPISODE_MARK_UNPLAYED)
            } + assigned
            ).sortedWith(compareBy<SyncOutboxEntity> { it.clientModifiedMs }.thenBy { it.id })
    }

    override suspend fun updateDownloadState(
        uuid: String,
        status: DownloadStatus,
        progressPct: Int,
        localAudioPath: String?,
    ) = mutex.withLock {
        queueState.value = queueState.value.map { ep ->
            if (ep.uuid == uuid) {
                ep.copy(
                    downloadStatus = status,
                    downloadProgressPct = progressPct,
                    localAudioPath = localAudioPath,
                )
            } else {
                ep
            }
        }
    }

    override suspend fun getShowNotes(episodeUuid: String): String? = mutex.withLock {
        showNotesMap[episodeUuid]?.html
    }

    override suspend fun saveShowNotes(notesByEpisodeUuid: Map<String, String>, fetchedAtMs: Long) = mutex.withLock {
        for ((uuid, html) in notesByEpisodeUuid) {
            showNotesMap[uuid] = EpisodeShowNotesEntity(
                episodeUuid = uuid,
                html = ShowNotesParser.capHtml(html),
                fetchedAtMs = fetchedAtMs,
            )
        }
    }

    override suspend fun getOutboxEntries(): List<SyncOutboxEntity> = mutex.withLock {
        outboxState.value.sortedWith(compareBy<SyncOutboxEntity> { it.clientModifiedMs }.thenBy { it.id })
    }

    override suspend fun addOutboxEntry(entry: SyncOutboxEntity): Long = mutex.withLock {
        val id = if (entry.id == 0L) nextOutboxId++ else entry.id
        val assigned = entry.copy(id = id)
        outboxState.value = (outboxState.value.filterNot { it.id == id } + assigned)
            .sortedWith(compareBy<SyncOutboxEntity> { it.clientModifiedMs }.thenBy { it.id })
        id
    }

    override suspend fun deleteOutboxEntries(ids: List<Long>) = mutex.withLock {
        val set = ids.toSet()
        outboxState.value = outboxState.value.filterNot { it.id in set }
    }

    override suspend fun deleteOutboxForEpisode(episodeUuid: String, types: List<OutboxActionType>) =
        mutex.withLock {
            val typeSet = types.toSet()
            outboxState.value = outboxState.value.filterNot {
                it.episodeUuid == episodeUuid && it.type in typeSet
            }
        }

    override suspend fun deleteOutboxByTypes(types: List<OutboxActionType>) = mutex.withLock {
        val typeSet = types.toSet()
        outboxState.value = outboxState.value.filterNot { it.type in typeSet }
    }

    override fun observeChapters(episodeUuid: String): Flow<List<ChapterEntity>> =
        chaptersState.map { it[episodeUuid].orEmpty() }

    override suspend fun getChapters(episodeUuid: String): List<ChapterEntity> = mutex.withLock {
        chaptersState.value[episodeUuid].orEmpty()
    }

    override suspend fun replaceChapters(episodeUuid: String, chapters: List<ChapterEntity>) = mutex.withLock {
        val updated = chaptersState.value.toMutableMap()
        updated[episodeUuid] = chapters.sortedBy { it.chapterIndex }
        chaptersState.value = updated
    }

    override suspend fun pruneOrphanedMetadata(activeEpisodeUuids: Set<String>) = mutex.withLock {
        chaptersState.value = chaptersState.value.filterKeys { it in activeEpisodeUuids }
        val iter = showNotesMap.keys.iterator()
        while (iter.hasNext()) {
            if (iter.next() !in activeEpisodeUuids) {
                iter.remove()
            }
        }
    }

    override suspend fun clearAllUserData() = mutex.withLock {
        queueState.value = emptyList()
        feedState.value = emptyList()
        subscribedPodcastsState.value = emptyList()
        outboxState.value = emptyList()
        chaptersState.value = emptyMap()
        showNotesMap.clear()
        podcastCatalogsMap.clear()
        podcastEpisodesMap.clear()
        artworkCacheMetaMap.clear()
    }

    override fun observeFeed(): Flow<List<FeedEpisodeEntity>> = feedState

    override suspend fun getFeed(): List<FeedEpisodeEntity> = mutex.withLock {
        feedState.value.sortedWith(FEED_REVERSE_CHRONO_COMPARATOR)
    }

    override suspend fun getFeedEpisode(uuid: String): FeedEpisodeEntity? = mutex.withLock {
        feedState.value.firstOrNull { it.uuid == uuid }
    }

    override suspend fun replaceFeed(episodes: List<FeedEpisodeEntity>) = mutex.withLock {
        val sorted = episodes
            .distinctBy { it.uuid }
            .sortedWith(FEED_REVERSE_CHRONO_COMPARATOR)
        if (feedState.value != sorted) {
            feedState.value = sorted
        }
    }

    override suspend fun updateFeedPlaybackState(
        uuid: String,
        playedUpToMs: Long,
        durationSec: Long,
        playingStatus: Int,
    ) = mutex.withLock {
        feedState.value = feedState.value.map { ep ->
            if (ep.uuid == uuid) {
                ep.copy(
                    playedUpToMs = playedUpToMs,
                    durationSec = if (durationSec > 0L) durationSec else ep.durationSec,
                    playingStatus = playingStatus,
                )
            } else {
                ep
            }
        }
    }

    override fun observeSubscribedPodcasts(): Flow<List<SubscribedPodcastEntity>> =
        subscribedPodcastsState

    override suspend fun getSubscribedPodcasts(): List<SubscribedPodcastEntity> = mutex.withLock {
        subscribedPodcastsState.value
    }

    override suspend fun replaceSubscribedPodcasts(podcasts: List<SubscribedPodcastEntity>) = mutex.withLock {
        val normalized = podcasts
            .filter { it.uuid.isNotBlank() }
            .distinctBy { it.uuid }
            .sortedWith(compareBy<SubscribedPodcastEntity>({ it.title.lowercase() }, { it.uuid }))
        if (subscribedPodcastsState.value != normalized) {
            subscribedPodcastsState.value = normalized
        }
    }

    override suspend fun getPodcastCatalog(podcastUuid: String): PodcastCatalogEntity? = mutex.withLock {
        val clean = podcastUuid.trim()
        if (clean.isEmpty()) null else podcastCatalogsMap[clean]
    }

    override suspend fun getAllPodcastCatalogs(): List<PodcastCatalogEntity> = mutex.withLock {
        podcastCatalogsMap.values.toList()
    }

    override suspend fun getPodcastEpisodes(podcastUuid: String): List<PodcastEpisodeEntity> = mutex.withLock {
        val clean = podcastUuid.trim()
        if (clean.isEmpty()) {
            emptyList()
        } else {
            podcastEpisodesMap.values
                .filter { it.podcastUuid == clean }
                .sortedWith(PODCAST_EPISODE_REVERSE_CHRONO_COMPARATOR)
        }
    }

    override suspend fun replacePodcastCatalog(
        catalog: PodcastCatalogEntity,
        episodes: List<PodcastEpisodeEntity>,
    ) = mutex.withLock {
        val cleanPodUuid = catalog.podcastUuid.trim()
        if (cleanPodUuid.isEmpty()) return@withLock
        val existingCatalog = podcastCatalogsMap[cleanPodUuid]
        val existingForShow = podcastEpisodesMap.values.filter { it.podcastUuid == cleanPodUuid }
        val existingByUuid = existingForShow.associateBy { it.uuid }

        val normalizedIncoming = episodes
            .asSequence()
            .filter { it.uuid.isNotBlank() }
            .map { ep -> ep.copy(uuid = ep.uuid.trim(), podcastUuid = cleanPodUuid) }
            .distinctBy { it.uuid }
            .sortedWith(PODCAST_EPISODE_REVERSE_CHRONO_COMPARATOR)
            .take(MAX_PERSISTED_EPISODES_PER_SHOW)
            .toList()

        val mergedEpisodes = normalizedIncoming.map { inc ->
            val prev = existingByUuid[inc.uuid]
            if (prev == null) {
                inc
            } else {
                val incomingHasUserState = inc.playedUpToMs > 0L ||
                    inc.playingStatus != EpisodePlayingStatus.NOT_PLAYED.code ||
                    inc.isArchived ||
                    inc.isStarred
                val resolvedDurationSec = if (inc.durationSec > 0L) inc.durationSec else prev.durationSec
                if (incomingHasUserState) {
                    inc.copy(durationSec = resolvedDurationSec)
                } else {
                    inc.copy(
                        durationSec = resolvedDurationSec,
                        playedUpToMs = prev.playedUpToMs,
                        playingStatus = prev.playingStatus,
                        isArchived = prev.isArchived,
                        isStarred = prev.isStarred,
                    )
                }
            }
        }

        val keepSet = mergedEpisodes.mapTo(HashSet(mergedEpisodes.size)) { it.uuid }
        for (old in existingForShow) {
            if (old.uuid !in keepSet) {
                podcastEpisodesMap.remove(old.uuid)
            }
        }
        for (ep in mergedEpisodes) {
            podcastEpisodesMap[ep.uuid] = ep
        }

        val resolvedLatestEpochMs = mergedEpisodes.maxOfOrNull { it.publishedEpochMs }
            ?: catalog.latestEpisodeEpochMs
        val resolvedUserStateFetchedAtMs = if (catalog.userStateFetchedAtMs > 0L) {
            catalog.userStateFetchedAtMs
        } else {
            existingCatalog?.userStateFetchedAtMs ?: 0L
        }
        podcastCatalogsMap[cleanPodUuid] = catalog.copy(
            podcastUuid = cleanPodUuid,
            latestEpisodeEpochMs = resolvedLatestEpochMs,
            userStateFetchedAtMs = resolvedUserStateFetchedAtMs,
        )
    }

    override suspend fun touchPodcastCatalogChecked(
        podcastUuid: String,
        fetchedAtMs: Long,
        etag: String?,
        lastModified: String?,
    ) = mutex.withLock {
        val clean = podcastUuid.trim()
        val existing = podcastCatalogsMap[clean] ?: return@withLock
        podcastCatalogsMap[clean] = existing.copy(
            catalogFetchedAtMs = fetchedAtMs,
            catalogEtag = etag?.trim()?.takeIf { it.isNotEmpty() } ?: existing.catalogEtag,
            catalogLastModified = lastModified?.trim()?.takeIf { it.isNotEmpty() } ?: existing.catalogLastModified,
            isDirty = false,
        )
    }

    override suspend fun upsertFeedReleasesIntoCachedCatalogs(
        feedEpisodes: List<FeedEpisodeEntity>,
    ): Set<String> = mutex.withLock {
        if (feedEpisodes.isEmpty() || podcastCatalogsMap.isEmpty()) return@withLock emptySet()
        val affected = LinkedHashSet<String>()
        val grouped = LinkedHashMap<String, MutableList<FeedEpisodeEntity>>()
        for (ep in feedEpisodes) {
            val podUuid = ep.podcastUuid.trim()
            val epUuid = ep.uuid.trim()
            if (podUuid.isNotEmpty() && epUuid.isNotEmpty()) {
                grouped.getOrPut(podUuid) { ArrayList() }.add(ep)
            }
        }
        for ((podUuid, podFeedEps) in grouped) {
            val catalog = podcastCatalogsMap[podUuid] ?: continue
            var hasMissingOrNewer = false
            var anyChanged = false
            var maxEpochMs = catalog.latestEpisodeEpochMs

            for (feedEp in podFeedEps) {
                val epUuid = feedEp.uuid.trim()
                val existing = podcastEpisodesMap[epUuid]?.takeIf { it.podcastUuid == podUuid }
                if (existing == null) {
                    hasMissingOrNewer = true
                    anyChanged = true
                    if (feedEp.publishedEpochMs > maxEpochMs) maxEpochMs = feedEp.publishedEpochMs
                    podcastEpisodesMap[epUuid] = PodcastEpisodeEntity(
                        uuid = epUuid,
                        podcastUuid = podUuid,
                        title = feedEp.title,
                        enclosureUrl = feedEp.enclosureUrl,
                        publishedIso = feedEp.publishedIso,
                        publishedEpochMs = feedEp.publishedEpochMs,
                        durationSec = feedEp.durationSec,
                        playedUpToMs = feedEp.playedUpToMs,
                        playingStatus = feedEp.playingStatus,
                        isArchived = feedEp.isArchived,
                        isStarred = false,
                    )
                } else {
                    if (feedEp.publishedEpochMs > catalog.latestEpisodeEpochMs) {
                        hasMissingOrNewer = true
                        if (feedEp.publishedEpochMs > maxEpochMs) maxEpochMs = feedEp.publishedEpochMs
                    }
                    val nextDur = if (feedEp.durationSec > 0L) feedEp.durationSec else existing.durationSec
                    val updated = existing.copy(
                        durationSec = nextDur,
                        playedUpToMs = feedEp.playedUpToMs,
                        playingStatus = feedEp.playingStatus,
                        isArchived = feedEp.isArchived,
                    )
                    if (updated != existing) {
                        podcastEpisodesMap[epUuid] = updated
                        anyChanged = true
                    }
                }
            }

            if (anyChanged) {
                val showEps = podcastEpisodesMap.values
                    .filter { it.podcastUuid == podUuid }
                    .sortedWith(PODCAST_EPISODE_REVERSE_CHRONO_COMPARATOR)
                if (showEps.size > MAX_PERSISTED_EPISODES_PER_SHOW) {
                    for (overflow in showEps.drop(MAX_PERSISTED_EPISODES_PER_SHOW)) {
                        podcastEpisodesMap.remove(overflow.uuid)
                    }
                }
            }

            if (hasMissingOrNewer) {
                podcastCatalogsMap[podUuid] = catalog.copy(
                    latestEpisodeEpochMs = maxOf(catalog.latestEpisodeEpochMs, maxEpochMs),
                    isDirty = true,
                )
                affected.add(podUuid)
            } else if (anyChanged) {
                affected.add(podUuid)
            }
        }
        affected
    }

    override suspend fun applyUserPodcastEpisodeStates(
        podcastUuid: String,
        statesByUuid: Map<String, UserPodcastEpisodeDto>,
        fetchedAtMs: Long,
    ): Boolean = mutex.withLock {
        val cleanPodUuid = podcastUuid.trim()
        if (cleanPodUuid.isEmpty()) return@withLock false
        var changed = false
        for ((epUuid, ep) in podcastEpisodesMap.entries.toList()) {
            if (ep.podcastUuid != cleanPodUuid) continue
            val dto = statesByUuid[epUuid] ?: continue
            val nextDurationSec = dto.durationSecOrNull?.takeIf { it > 0L } ?: ep.durationSec
            val nextPlayedUpToMs = dto.playedUpToMsOrNull ?: ep.playedUpToMs
            val nextPlayingStatus = EpisodePlayingStatus.fromCode(dto.playingStatus).code
            val nextIsArchived = dto.isDeleted ?: ep.isArchived
            val nextIsStarred = dto.starred ?: ep.isStarred
            val updated = ep.copy(
                durationSec = nextDurationSec,
                playedUpToMs = nextPlayedUpToMs,
                playingStatus = nextPlayingStatus,
                isArchived = nextIsArchived,
                isStarred = nextIsStarred,
            )
            if (updated != ep) {
                podcastEpisodesMap[epUuid] = updated
                changed = true
            }
        }
        podcastCatalogsMap[cleanPodUuid]?.let { existing ->
            podcastCatalogsMap[cleanPodUuid] = existing.copy(userStateFetchedAtMs = fetchedAtMs)
        }
        changed
    }

    override suspend fun updateCatalogEpisodePlaybackState(
        uuid: String,
        playedUpToMs: Long,
        durationSec: Long,
        playingStatus: Int,
    ) = mutex.withLock {
        val clean = uuid.trim()
        val existing = podcastEpisodesMap[clean] ?: return@withLock
        podcastEpisodesMap[clean] = existing.copy(
            playedUpToMs = playedUpToMs,
            durationSec = if (durationSec > 0L) durationSec else existing.durationSec,
            playingStatus = playingStatus,
        )
    }

    override suspend fun getBackfillEpisodesPage(
        beforeEpochMs: Long?,
        beforeUuid: String?,
        limit: Int,
    ): List<PodcastEpisodeEntity> = mutex.withLock {
        if (limit <= 0) return@withLock emptyList()
        podcastEpisodesMap.values
            .asSequence()
            .filter { ep ->
                if (beforeEpochMs == null || beforeUuid == null) {
                    true
                } else {
                    ep.publishedEpochMs < beforeEpochMs ||
                        (ep.publishedEpochMs == beforeEpochMs && ep.uuid > beforeUuid)
                }
            }
            .sortedWith(PODCAST_EPISODE_REVERSE_CHRONO_COMPARATOR)
            .take(limit)
            .toList()
    }

    override suspend fun pruneOrphanedPodcastCatalogs(activePodcastUuids: Set<String>) {
        mutex.withLock {
            if (activePodcastUuids.isEmpty()) {
                podcastCatalogsMap.clear()
                podcastEpisodesMap.clear()
                artworkCacheMetaMap.clear()
            } else {
                podcastCatalogsMap.keys.retainAll(activePodcastUuids)
                podcastEpisodesMap.entries.removeAll { it.value.podcastUuid !in activePodcastUuids }
                artworkCacheMetaMap.keys.retainAll(activePodcastUuids)
            }
        }
    }

    override suspend fun getArtworkCacheMeta(podcastUuid: String): ArtworkCacheMetaEntity? = mutex.withLock {
        val clean = podcastUuid.trim()
        if (clean.isEmpty()) null else artworkCacheMetaMap[clean]
    }

    override suspend fun upsertArtworkCacheMeta(meta: ArtworkCacheMetaEntity) = mutex.withLock {
        val clean = meta.podcastUuid.trim()
        if (clean.isNotEmpty()) {
            artworkCacheMetaMap[clean] = if (meta.podcastUuid == clean) meta else meta.copy(podcastUuid = clean)
        }
    }

    override suspend fun clearArtworkCacheMeta() = mutex.withLock {
        artworkCacheMetaMap.clear()
    }
}

internal fun allocateTestBitmap(): android.graphics.Bitmap {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
    val unsafe = unsafeField.get(null)
    val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
    return allocateInstance.invoke(unsafe, android.graphics.Bitmap::class.java) as android.graphics.Bitmap
}
