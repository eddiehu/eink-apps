package com.epod.podcasts.ui

import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PodcastEpisodesSortOrder
import com.epod.podcasts.playback.PlaybackState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.epod.podcasts.data.db.ChapterEntity
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.PodcastDetailData
import com.epod.podcasts.data.db.PodcastDetailEpisode
import com.epod.podcasts.data.db.QueueCandidate
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.db.parsePublishedEpochMs
import com.epod.podcasts.data.db.toQueueCandidate
import com.epod.podcasts.data.media.ChapterExtractor
import com.epod.podcasts.data.media.EpisodeNotesTarget
import com.epod.podcasts.data.media.ParsedShowNotes
import com.epod.podcasts.data.sync.SyncCoordinator

/**
 * Owns PodcastDetail & EpisodeDetail state slices, SWR loading, sort preferences,
 * notes/chapters loading for EpisodeDetail, and overlay normalization for [PodcastsViewModel].
 */
internal class PodcastDetailController(
    private val authStore: AuthStore,
    private val syncCoordinator: SyncCoordinator,
    private val chapterExtractor: ChapterExtractor,
    private val scope: CoroutineScope,
    private val defaultDispatcher: CoroutineDispatcher,
    private val artworkRevalidator: suspend (podcastUuid: String, fallbackUrl: String?, force: Boolean) -> Boolean,
    private val onShowToast: (String) -> Unit,
) {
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

    private data class EpisodeDetailRawMedia(
        val queue: List<QueuedEpisodeEntity>,
        val nowPlaying: QueuedEpisodeEntity?,
        val feed: List<FeedEpisodeEntity>,
        val playbackState: PlaybackState,
        val podcastDetail: PodcastDetailUiState,
    )

    private data class PodcastDetailOverlayTrigger(
        val activePodcastUuid: String,
        val activeHeadUuid: String?,
        val queueProjection: List<Triple<String, Int, Long>>,
        val feedProjection: List<Triple<String, Int, Long>>,
        val detailMutationVersion: Long,
    )

    private val _podcastDetailState = MutableStateFlow(PodcastDetailUiState())
    val podcastDetailStateFlow: StateFlow<PodcastDetailUiState> = _podcastDetailState.asStateFlow()

    private val _detailCacheNonce = MutableStateFlow(0L)
    val detailCacheNonceFlow: StateFlow<Long> = _detailCacheNonce.asStateFlow()

    private val podcastSortNewestFirstByUuid = mutableMapOf<String, Boolean>()
    private val _episodeDetailTarget = MutableStateFlow<EpisodeDetailTarget?>(null)
    private val _episodeDetailNotes = MutableStateFlow(EpisodeDetailNotesState())

    private var podcastDetailLoadJob: Job? = null
    private var episodeDetailChaptersJob: Job? = null
    private var episodeDetailNotesJob: Job? = null

    fun detailFlow(
        mergedFeedFlow: Flow<List<FeedEpisodeEntity>>,
        playbackStateFlow: StateFlow<PlaybackState>,
    ): Flow<DetailSnapshot> {
        val episodeDetailMediaFlow = combine(
            syncCoordinator.queueFlow,
            syncCoordinator.nowPlayingFlow,
            mergedFeedFlow,
            playbackStateFlow,
            _podcastDetailState,
        ) { queue, nowPlaying, feed, playbackState, podcastDetail ->
            EpisodeDetailRawMedia(queue, nowPlaying, feed, playbackState, podcastDetail)
        }
        val episodeDetailFlow = combine(
            _episodeDetailTarget,
            _episodeDetailNotes,
            episodeDetailMediaFlow,
        ) { target, notes, media ->
            resolveEpisodeDetailUiState(target, notes, media)
        }.distinctUntilChanged().flowOn(defaultDispatcher)

        return combine(
            _podcastDetailState,
            episodeDetailFlow,
        ) { podcastDetail, episodeDetail ->
            DetailSnapshot(podcastDetail, episodeDetail)
        }.distinctUntilChanged()
    }

    fun startOverlaySync(
        mediaFlow: Flow<MediaSnapshot>,
        browseStackFlow: StateFlow<List<BrowseRoute>>,
        overlayRouteFlow: StateFlow<AppRoute?>,
    ) {
        scope.launch {
            combine(
                mediaFlow,
                syncCoordinator.detailMutationVersionFlow,
                browseStackFlow,
                overlayRouteFlow,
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
    }

    fun updateProtectedDetailTargetsFromStack(stack: List<BrowseRoute>) {
        val activePodcast = (stack.lastOrNull { it is AppRoute.PodcastDetail } as? AppRoute.PodcastDetail)?.podcastUuid
        syncCoordinator.setActiveDetailPodcastUuid(activePodcast)
        val protectedEpisodes = stack.mapNotNullTo(HashSet()) { route ->
            (route as? AppRoute.EpisodeDetail)?.episodeUuid
        }
        syncCoordinator.setProtectedDetailEpisodeUuids(protectedEpisodes)
    }

    fun syncDetailStateWithBrowseStack(stack: List<BrowseRoute>) {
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

    fun resetDetailStateOnAuthLoss() {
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

    fun onPodcastDetailOpened(
        podcastUuid: String,
        isReturningToExistingDetail: Boolean,
        fallbackTitle: String,
        fallbackAuthor: String,
    ) {
        if (isReturningToExistingDetail && hasLoadedFullPodcastDetail(podcastUuid)) {
            refreshPodcastDetailOverlaysOnly(podcastUuid)
        } else {
            loadPodcastDetail(
                podcastUuid = podcastUuid,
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

    fun onEpisodeDetailOpened(
        candidate: QueueCandidate,
        publishedEpochMs: Long,
    ) {
        val resolvedEpochMs = publishedEpochMs.takeIf { it > 0L }
            ?: parsePublishedEpochMs(candidate.publishedIso)
        _episodeDetailTarget.value = EpisodeDetailTarget(
            candidate = candidate,
            publishedEpochMs = resolvedEpochMs,
        )
        loadEpisodeDetailNotesAndChapters(candidate.uuid, candidate.podcastUuid)
    }

    fun resolveCandidateForEpisodeIfNeeded(episodeUuid: String, podcastUuid: String): QueueCandidate? {
        if (_episodeDetailTarget.value?.candidate?.uuid == episodeUuid) {
            return null
        }
        return resolveCandidateForEpisode(episodeUuid, podcastUuid)
    }

    fun onBackToBrowseTop(
        newTop: BrowseRoute?,
        preResolvedCandidate: QueueCandidate?,
    ) {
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
                    (preResolvedCandidate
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
    }

    fun onMarkCandidatePlayedSucceeded(candidate: QueueCandidate) {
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

    fun onMarkCandidateUnplayedSucceeded(candidate: QueueCandidate) {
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
        podcastDetailLoadJob = scope.launch {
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
            podcastDetailLoadJob = scope.launch {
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

        podcastDetailLoadJob = scope.launch {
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
                    onShowToast("Couldn't refresh episodes.")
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
                onShowToast("Couldn't refresh episodes.")
            }
        }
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

        episodeDetailChaptersJob = scope.launch {
            chapterExtractor.observeChapters(episodeUuid)
                .catch { emit(emptyList()) }
                .collect { liveChapters ->
                    _episodeDetailNotes.update { st ->
                        if (st.episodeUuid == episodeUuid) st.copy(chapters = liveChapters) else st
                    }
                }
        }

        episodeDetailNotesJob = scope.launch {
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

    private inline fun <T> runCatchingNonCancellable(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Result.failure(t)
        }

    companion object {
        private val PODCAST_DETAIL_NEWEST_FIRST_COMPARATOR: Comparator<PodcastDetailEpisode> =
            compareByDescending<PodcastDetailEpisode> { it.publishedEpochMs }.thenBy { it.uuid }
        private val PODCAST_DETAIL_OLDEST_FIRST_COMPARATOR: Comparator<PodcastDetailEpisode> =
            compareBy<PodcastDetailEpisode> { it.publishedEpochMs }.thenBy { it.uuid }
    }
}
