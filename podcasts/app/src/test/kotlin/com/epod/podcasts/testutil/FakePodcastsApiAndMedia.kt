package com.epod.podcasts.testutil

import androidx.media3.common.C
import androidx.media3.common.Player
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.storage.EInkAppearancePreferences
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.test.InMemoryAppearancePrefs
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
import com.epod.podcasts.data.db.AppPreferences
import com.epod.podcasts.data.db.ArtworkCacheMetaEntity
import com.epod.podcasts.data.db.ChapterEntity
import com.epod.podcasts.data.db.DownloadStatus
import com.epod.podcasts.data.db.EpisodeShowNotesEntity
import com.epod.podcasts.data.db.FEED_REVERSE_CHRONO_COMPARATOR
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.MAX_PERSISTED_EPISODES_PER_SHOW
import com.epod.podcasts.data.db.OutboxActionType
import com.epod.podcasts.data.db.PODCAST_EPISODE_REVERSE_CHRONO_COMPARATOR
import com.epod.podcasts.data.db.PodcastCatalogEntity
import com.epod.podcasts.data.db.PodcastEpisodeEntity
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.PodcastsLayoutMode
import com.epod.podcasts.data.db.PodcastsSortOrder
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.db.SubscribedPodcastEntity
import com.epod.podcasts.data.db.SyncOutboxEntity
import com.epod.podcasts.data.db.parsePublishedEpochMs
import com.epod.podcasts.data.media.EpisodeDownloadController
import com.epod.podcasts.data.media.ShowNotesParser
import com.epod.podcasts.data.media.StorageStats
import com.epod.podcasts.data.sync.PlaybackSyncBridge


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

