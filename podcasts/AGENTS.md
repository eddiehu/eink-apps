# Podcasts (`com.epod.podcasts`) Agent Instructions

## Module Map (`podcasts/app/src/`)
- Shared dependency: `include(":core-eink")` -> `implementation(project(":core-eink"))` (`EInkTheme`, `EInkPrimitives`, `EInkIcons`, `KompaktPreview`, `EInkSettingsScaffold`, `EInkDevSettingsScreen`, `PerformanceDiagnostics`, `LauncherIconManager`, `SafeKey`, `BoundedMemoryCache`, `MonochromeLuminanceConverter`, `ImageHeaderSniffer`, `EncryptedSharedPreferencesFactory`).
- Root (`main/`): `baseline-prof.txt`; `main/kotlin/com/epod/podcasts/`: `PodcastsApplication.kt`, `AppContainer.kt`, `MainActivity.kt`.
- `api/`: `AuthStore.kt`, `AuthInterceptorAndAuthenticator.kt`, `PocketCastsApiClient.kt`, `PocketCastsModels.kt`.
- `data/`: `PodcastsDatabase.kt`, `PodcastsEntities.kt`, `PodcastLocalStore.kt`, `SyncCoordinator.kt`, `EpisodeDownloadManager.kt`, `ChapterExtractor.kt`, `BinaryMediaChapterParser.kt`, `ShowNotesParser.kt`, `MonochromeArtworkRepository.kt`, `AppPreferences.kt`, `NetworkMonitor.kt`.
- `playback/`: `PlaybackService.kt`, `PlayerController.kt` (`AudioPlayerController`), `BatteryOptimizationHelper.kt`.
- `ui/`: `PodcastsViewModel.kt`, `components/` (`EInkFormatters`), `screens/` (`LoginScreen`, `QueueScreen`, `NowPlayingScreen`, `ChaptersScreen`, `DescriptionScreen`, `SettingsScreen`).
- `test/kotlin/com/epod/podcasts/`: `PocketCastsApiClientTest`, `ChapterExtractorAndShowNotesTest`, `EpisodeDownloadManagerTest`, `MonochromeArtworkRepositoryTest`, `SyncCoordinatorTest`, `AudioPlayerControllerTest`, `PlaybackServiceTest`, `EInkFormattersTest`, `PodcastsViewModelTest`, `testutil/TestFakes`.

## Pocket Casts Auth & Sync Invariants
- **Token Refresh (`AuthInterceptorAndAuthenticator`)**: Synchronized `TokenRefreshAuthenticator` uses a double-checked lock on `POST /user/token`. Clear session **only** on HTTP 400/401/403; preserve tokens on transient `IOException`.
- **Account Isolation**: `SyncCoordinator` tracks `sessionOwnerUserUuid` (`AppPreferences`) and wipes all local Room tables, downloaded audio, and artwork on logout or account switch.
- **Queue Index `0` Invariant**: Index `0` in `queued_episodes` is **always** the active Now Playing episode; `QueueScreen` renders `queue.drop(1)`.
  - `PLAY_NOW` bumps tapped episode to index `0` and shifts prior `0` to `1`.
  - `Mark Played` enqueues `EPISODE_MARK_PLAYED` + `UP_NEXT_REMOVE` and immediately deletes `.audio`/`.part` files + orphaned metadata/art.
- **Recomposition Guard (`PodcastsViewModel.mediaFlow`)**: Strip transient download/checkpoint fields from `nowPlayingEpisode` and index `0` timestamps from `queue` (`normalizeQueueForUi` / `normalizeNowPlayingForUi`) so 15s SQLite progress checkpoints never trigger UI recomposition storms.
- **Sync Cadence**: `MainActivity` runs 60s foreground queue reconciliation **only** while `RESUMED` + `isScreenInteractive`; `SyncCoordinator` skips redundant catalog fetches within `FULL_RECONCILE_TTL_MS` (5 min) when `up_next/sync` is unmodified.

## Playback, Downloads & Chapters Invariants
- **Media3 Service (`PlaybackService` + `AudioPlayerController`)**:
  - Configured with `C.AUDIO_CONTENT_TYPE_SPEECH`, `C.WAKE_MODE_NETWORK`, silent `IMPORTANCE_LOW` notification channel (`epod_podcasts_playback_silent`), and `BatteryOptimizationHelper` for MuditaOS K / DuraSpeed exemptions.
  - Validate caller UID in `PlaybackService` and strip `COMMAND_SET_MEDIA_ITEM` / `COMMAND_CHANGE_MEDIA_ITEMS` from external controllers.
  - Upgrade active streams seamlessly to local `.audio` files on download completion; support speeds `0.8x/1.0x/1.2x/1.5x/2.0x` and skips `-15s`/`+30s`.
- **Cadence Split (`0 Hz` Screen-Off)**: `AudioPlayerController` writes local SQLite checkpoints every 15s (`LOCAL_CHECKPOINT_INTERVAL_MS`) and remote `/sync/update_episode` every 60s (`REMOTE_CHECKPOINT_INTERVAL_MS`) without pushing UI ticks when screen-off. `MainActivity` polls UI position via `eInkPollIntervalMs` (`5s` E-Ink, `1s` Non-E-Ink) only while `RESUMED` + `isScreenInteractive` + `isPlaying` on `NowPlaying` or `Chapters`.
- **Downloads (`EpisodeDownloadManager`)**: Sequential queue download to `filesDir/episodes/{uuid}.audio` via `.part` + HTTP `Range` (`416` resets `.part`, `1.5 GB` max, coarse `25%` DB progress updates), then triggers embedded chapter scan.
- **3-Tier Chapters & Show Notes**: Podcasting 2.0 JSON (`cache.pocketcasts.com`) → seek-based `BinaryMediaChapterParser` (MP3 ID3v2.3/2.4 `CHAP`, MP4 `chpl`) → linear `O(N)` `ShowNotesParser` (`mm:ss`/`hh:mm:ss` seek links).

## 2-Axis Navigation & Pagination
- **2-Axis Navigation & Pagination**:
  - **Vertical**: `Up Next` (`QueueScreen`: uniform fixed-height paged cells in E-Ink mode, `EInkScrollableList` with pull-to-refresh and hidden page pill in Non-E-Ink mode) ↕ `Now Playing` (`NowPlayingScreen`, edge-to-edge `1:1` art when width `<= 480.dp`).
  - **Horizontal**: `ChaptersScreen` (left pane — swipe right from Now Playing) ↔ `NowPlayingScreen` (center) ↔ `DescriptionScreen` (right pane — swipe left from Now Playing; `Prev`/`Next` paged show notes via `TextMeasurer` `paginateShowNotesBlocks`).
- **Settings & Artwork (`SettingsScreen`, `MonochromeArtworkRepository`)**: Uses full-width 3-way `NIGHT MODE` (`Auto` / `Off` / `On`) above 2-column `APP ICON` + `NON E-INK MODE` (`Off` / `On`) via `EInkSettingsScaffold`. `nonEInkMode` switches artwork caching between `.v2.png` (`mono:`) and resized `.color.png` (`color:`), with offline sibling fallback and reload on toggle.
