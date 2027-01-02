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


@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.drainTasks() {
    runCurrent()
    advanceUntilIdle()
    runCurrent()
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

class InMemoryAppPreferences private constructor(
    private val appearance: InMemoryAppearancePrefs,
    playbackSpeed: Float,
    override var upNextServerModified: Long,
    override var lastLocalInteractionEpochMs: Long,
    lastSyncEpochMs: Long?,
    podcastsLayoutMode: PodcastsLayoutMode,
    podcastsSortOrder: PodcastsSortOrder,
    podcastsShowTitles: Boolean,
    sessionOwnerUserUuid: String?,
) : AppPreferences, EInkAppearancePreferences by appearance {
    constructor(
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
        upNextServerModified: Long = 0L,
        lastLocalInteractionEpochMs: Long = 0L,
        lastSyncEpochMs: Long? = null,
        kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
        muditaKompaktMode: Boolean = false,
        muditaDisplayMode: MuditaDisplayMode = MuditaDisplayMode.DEFAULT,
        podcastsLayoutMode: PodcastsLayoutMode = PodcastsLayoutMode.GRID_3,
        podcastsSortOrder: PodcastsSortOrder = PodcastsSortOrder.ALPHABETICAL,
        podcastsShowTitles: Boolean = true,
        sessionOwnerUserUuid: String? = null,
    ) : this(
        appearance = InMemoryAppearancePrefs(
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
        ),
        playbackSpeed = playbackSpeed,
        upNextServerModified = upNextServerModified,
        lastLocalInteractionEpochMs = lastLocalInteractionEpochMs,
        lastSyncEpochMs = lastSyncEpochMs,
        podcastsLayoutMode = podcastsLayoutMode,
        podcastsSortOrder = podcastsSortOrder,
        podcastsShowTitles = podcastsShowTitles,
        sessionOwnerUserUuid = sessionOwnerUserUuid,
    )

    @Volatile
    private var sessionOwnerUuid: String? = sessionOwnerUserUuid?.takeIf { it.isNotBlank() }

    private val _playbackSpeedFlow = MutableStateFlow(playbackSpeed.coerceIn(0.5f, 3.0f))
    private val _lastSyncEpochMsFlow = MutableStateFlow(lastSyncEpochMs)
    private val _podcastsLayoutModeFlow = MutableStateFlow(podcastsLayoutMode)
    private val _podcastsSortOrderFlow = MutableStateFlow(podcastsSortOrder)
    private val _podcastsShowTitlesFlow = MutableStateFlow(podcastsShowTitles)

    override val playbackSpeedFlow: StateFlow<Float> = _playbackSpeedFlow.asStateFlow()
    override val lastSyncEpochMsFlow: StateFlow<Long?> = _lastSyncEpochMsFlow.asStateFlow()
    override val podcastsLayoutModeFlow: StateFlow<PodcastsLayoutMode> = _podcastsLayoutModeFlow.asStateFlow()
    override val podcastsSortOrderFlow: StateFlow<PodcastsSortOrder> = _podcastsSortOrderFlow.asStateFlow()
    override val podcastsShowTitlesFlow: StateFlow<Boolean> = _podcastsShowTitlesFlow.asStateFlow()

    override fun getSessionOwnerUserUuid(): String? = sessionOwnerUuid

    override fun setSessionOwnerUserUuid(uuid: String?) {
        sessionOwnerUuid = uuid?.takeIf { it.isNotBlank() }
    }

    override fun setPlaybackSpeed(speed: Float) {
        _playbackSpeedFlow.value = speed.coerceIn(0.5f, 3.0f)
    }

    override fun setLastSyncEpochMs(epochMs: Long?) {
        _lastSyncEpochMsFlow.value = epochMs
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

