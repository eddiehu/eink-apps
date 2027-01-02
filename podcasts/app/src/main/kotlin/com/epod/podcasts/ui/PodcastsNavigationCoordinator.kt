package com.epod.podcasts.ui

import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.data.db.QueueCandidate
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.sync.SyncCoordinator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class PodcastsNavigationCoordinator(
    private val authStore: AuthStore,
    private val syncCoordinator: SyncCoordinator,
    private val detailController: PodcastDetailController,
    private val artworkCoordinator: NowPlayingArtworkCoordinator,
    private val currentActiveEpisode: () -> QueuedEpisodeEntity?,
    private val onEnsureNotesAndChaptersLoaded: (QueuedEpisodeEntity) -> Unit,
    private val onRefreshStorageStats: () -> Unit,
) {
    private val _browseStack = MutableStateFlow<List<BrowseRoute>>(listOf(AppRoute.Queue))
    val browseStackFlow: StateFlow<List<BrowseRoute>> = _browseStack.asStateFlow()

    private val _overlayRoute = MutableStateFlow<AppRoute?>(
        if (authStore.isLoggedIn && syncCoordinator.queueFlow.value.isNotEmpty()) {
            AppRoute.NowPlaying
        } else {
            null
        },
    )
    val overlayRouteFlow: StateFlow<AppRoute?> = _overlayRoute.asStateFlow()

    private val _selectedHomeTab = MutableStateFlow(PodcastsHomeTab.UP_NEXT)
    val selectedHomeTabFlow: StateFlow<PodcastsHomeTab> = _selectedHomeTab.asStateFlow()

    private val _topBarMode = MutableStateFlow(NowPlayingTopBarMode.Default)
    val topBarModeFlow: StateFlow<NowPlayingTopBarMode> = _topBarMode.asStateFlow()

    private var hasUserNavigated = false

    fun computeEffectiveRoute(
        isLoggedIn: Boolean,
        browseStack: List<BrowseRoute>,
        overlayRoute: AppRoute?,
    ): AppRoute = when {
        !isLoggedIn -> AppRoute.Login
        overlayRoute != null -> overlayRoute
        else -> browseStack.lastOrNull() ?: AppRoute.Queue
    }

    fun currentEffectiveRoute(): AppRoute =
        computeEffectiveRoute(authStore.isLoggedIn, _browseStack.value, _overlayRoute.value)

    fun maybeOpenNowPlayingOnColdQueueLoad(queue: List<QueuedEpisodeEntity>) {
        if (authStore.isLoggedIn &&
            !hasUserNavigated &&
            _overlayRoute.value == null &&
            _browseStack.value == listOf(AppRoute.Queue) &&
            queue.isNotEmpty()
        ) {
            _overlayRoute.value = AppRoute.NowPlaying
        }
    }

    fun onActiveEpisodeChanged(nextEpisodeUuid: String?) {
        _topBarMode.value = NowPlayingTopBarMode.Default
        val currentOverlay = _overlayRoute.value
        if (nextEpisodeUuid != null) {
            when (currentOverlay) {
                is AppRoute.Chapters -> _overlayRoute.value = AppRoute.Chapters(nextEpisodeUuid)
                is AppRoute.Description -> _overlayRoute.value = AppRoute.Description(nextEpisodeUuid)
                else -> Unit
            }
        } else if (currentOverlay is AppRoute.Chapters || currentOverlay is AppRoute.Description) {
            _overlayRoute.value = null
        }
    }

    fun resetForAuthOrAccountChange() {
        hasUserNavigated = false
        _browseStack.value = listOf(AppRoute.Queue)
        _overlayRoute.value = null
        _selectedHomeTab.value = PodcastsHomeTab.UP_NEXT
        _topBarMode.value = NowPlayingTopBarMode.Default
    }

    fun onSignInSucceeded(hasQueue: Boolean) {
        hasUserNavigated = true
        _browseStack.value = listOf(AppRoute.Queue)
        _overlayRoute.value = if (hasQueue) AppRoute.NowPlaying else null
    }

    fun onSignOutStarted() {
        hasUserNavigated = false
        _selectedHomeTab.value = PodcastsHomeTab.UP_NEXT
        _topBarMode.value = NowPlayingTopBarMode.Default
    }

    fun onSignOutCompleted() {
        _browseStack.value = listOf(AppRoute.Queue)
        _overlayRoute.value = null
    }

    fun collapsePlayerSheet() {
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = null
    }

    fun openNowPlaying(retryArtwork: Boolean = true) {
        hasUserNavigated = true
        _overlayRoute.value = AppRoute.NowPlaying
        if (retryArtwork) {
            artworkCoordinator.retryMissingArtworkIfNeeded()
        }
    }

    fun openNowPlayingForPlaybackStart() {
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = AppRoute.NowPlaying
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
        detailController.updateProtectedDetailTargetsFromStack(nextStack)
        detailController.syncDetailStateWithBrowseStack(nextStack)
        detailController.onPodcastDetailOpened(
            podcastUuid = cleanUuid,
            isReturningToExistingDetail = isReturningToExistingDetail,
            fallbackTitle = fallbackTitle,
            fallbackAuthor = fallbackAuthor,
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
        detailController.updateProtectedDetailTargetsFromStack(nextStack)
        detailController.onEpisodeDetailOpened(candidate, publishedEpochMs)
    }

    private fun returnToTarget(route: AppRoute): AppRoute = when (route) {
        is AppRoute.Settings -> route.returnTo
        is AppRoute.AppearanceSettings -> route.returnTo
        is AppRoute.UiFontPicker -> route.returnTo
        is AppRoute.DevSettings -> route.returnTo
        else -> route
    }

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
        onRefreshStorageStats()
        _overlayRoute.value = AppRoute.DevSettings(returnTo = returnTarget)
    }

    fun openChapters() {
        val targetEpisode = currentActiveEpisode() ?: return
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = AppRoute.Chapters(episodeUuid = targetEpisode.uuid)
        onEnsureNotesAndChaptersLoaded(targetEpisode)
    }

    fun openDescription() {
        val targetEpisode = currentActiveEpisode() ?: return
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = AppRoute.Description(episodeUuid = targetEpisode.uuid)
        onEnsureNotesAndChaptersLoaded(targetEpisode)
    }

    fun resetTopBarMode() {
        if (_topBarMode.value != NowPlayingTopBarMode.Default) {
            _topBarMode.value = NowPlayingTopBarMode.Default
        }
    }

    fun setTopBarMode(mode: NowPlayingTopBarMode) {
        _topBarMode.value = mode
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

    fun navigateBack(): Boolean {
        val current = currentEffectiveRoute()
        return when (current) {
            AppRoute.Login -> false
            is AppRoute.Chapters, is AppRoute.Description -> {
                _overlayRoute.value = AppRoute.NowPlaying
                true
            }
            is AppRoute.Settings -> {
                val sanitized = sanitizePodcastsReturnRoute(current.returnTo)
                _overlayRoute.value = when (sanitized) {
                    AppRoute.NowPlaying,
                    is AppRoute.Chapters,
                    is AppRoute.Description -> sanitized
                    else -> null
                }
                true
            }
            is AppRoute.AppearanceSettings -> {
                _overlayRoute.value = AppRoute.Settings(returnTo = sanitizePodcastsReturnRoute(current.returnTo))
                true
            }
            is AppRoute.UiFontPicker -> {
                _overlayRoute.value = AppRoute.Settings(returnTo = sanitizePodcastsReturnRoute(current.returnTo))
                true
            }
            is AppRoute.DevSettings -> {
                _overlayRoute.value = AppRoute.Settings(returnTo = sanitizePodcastsReturnRoute(current.returnTo))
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
                    val resolvedEpisodeCandidate = if (newTop is AppRoute.EpisodeDetail) {
                        detailController.resolveCandidateForEpisodeIfNeeded(newTop.episodeUuid, newTop.podcastUuid)
                    } else {
                        null
                    }
                    _browseStack.value = popped
                    detailController.updateProtectedDetailTargetsFromStack(popped)
                    detailController.syncDetailStateWithBrowseStack(popped)
                    detailController.onBackToBrowseTop(newTop, resolvedEpisodeCandidate)
                    true
                } else {
                    false
                }
            }
        }
    }
}
