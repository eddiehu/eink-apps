# Podcasts (`com.epod.podcasts`)

## Map (`podcasts/app/src/`)
- `:core-eink` (`core-eink/AGENTS.md`): `EInkTheme`, `EInkPrimitives`, `EInkScrollable`, `EInkResponsivePadding`, `EInkCutoutOverlay`, `EInkSettingsScaffold`, `KompaktPreview`, `MonochromeArtworkCache`.
- Root (`main/`): `baseline-prof.txt`, `PodcastsApplication`, `AppContainer`, `MainActivity`.
- `api/`: `AuthStore`, `AuthInterceptorAndAuthenticator`, `PocketCastsApiClient`, `PocketCastsModels`, `PodcastsTransportGuardInterceptor`.
- `data/`: `PodcastsDatabase`, `PodcastsEntities`, `PodcastLocalStore`, `SyncCoordinator`, `EpisodeDownloadManager`, `ChapterExtractor`, `BinaryMediaChapterParser`, `ChapterTextDecoding`, `ShowNotesParser`, `MonochromeArtworkRepository`, `AppPreferences`.
- `playback/`: `PlaybackService`, `PlayerController` (`AudioPlayerController`), `OkHttpStreamDataSource`, `BatteryOptimizationHelper`.
- `ui/`: `PodcastsViewModel`, `components/` (`EInkFormatters`), `screens/` (`LoginScreen`, `QueueScreen`, `NowPlayingScreen`, `ChaptersScreen`, `DescriptionScreen`, `SettingsScreen`).
- `test/kotlin/`: `android/net/TestUri`; `com/epod/podcasts/`: `PocketCastsApiClientTest`, `PodcastsTransportGuardAndStreamTest`, `ChapterExtractorAndShowNotesTest`, `data/AppPreferencesTest`, `EpisodeDownloadManagerTest`, `MonochromeArtworkRepositoryTest`, `data/PodcastsDatabaseSqliteTest`, `SyncCoordinatorTest`, `AudioPlayerControllerTest`, `PlaybackServiceTest`, `EInkFormattersTest`, `PodcastsViewModelTest`, `screenshot/PodcastsKompaktScreenshotTest`, `testutil/TestFakes` (+ `:core-eink` `test-sqlite` JDBC).

## Pocket Casts Auth, Cold Start & Sync
- **Cold Start & Login (`AppContainer`, `MainActivity`, `LoginScreen`)**: Non-blocking `bootstrap*` splash (`EInkBootstrapSplash`) until `isCoreReadyFlow` finishes Keystore/Room/HTTP warm on IO, then `PodcastsViewModel` + `reportFullyDrawn()`. `LoginScreen` sets `EInkAutofillType` (`EmailAddress`/`Username` + `Password` + `isPassword`); `MainActivity` calls `AutofillManager.commit()` on `Login` -> signed-in route transition.
- **Token Refresh (`AuthInterceptorAndAuthenticator`)**: Synchronized `TokenRefreshAuthenticator` double-checks `POST /user/token`. Clear session only on HTTP 400/401/403; keep tokens on `IOException`.
- **Account Isolation & SQLite**: `SyncCoordinator` tracks `sessionOwnerUserUuid` (`AppPreferences`), wiping local Room tables, audio, and art on logout/switch; `RoomPodcastLocalStore` chunks `deleteOutboxEntries`/`deleteByUuids` by `SQLITE_MAX_BIND_PARAMS`.
- **Queue Index `0`**: Index `0` in `queued_episodes` is Now Playing; `QueueScreen` renders `queue.drop(1)`. `PLAY_NOW` bumps tapped to `0` (`0`->`1`); `Mark Played` enqueues `EPISODE_MARK_PLAYED`+`UP_NEXT_REMOVE` and deletes `.audio`/`.part`+orphan metadata/art.
- **Recomposition Guard (`PodcastsViewModel.mediaFlow`)**: Strip transient download/checkpoint fields from `nowPlayingEpisode` and index-`0` timestamps from `queue` (`normalizeQueueForUi`/`normalizeNowPlayingForUi`) so 15s checkpoints don't storm UI.
- **Sync Cadence**: `MainActivity` runs 60s FG queue sync only when `RESUMED`+`isScreenInteractive`; `SyncCoordinator` skips redundant catalog fetches within `FULL_RECONCILE_TTL_MS` (5 min) if `up_next/sync` is unmodified.

## Playback, Downloads & Chapters
- **Media3 (`PlaybackService`, `AudioPlayerController`, `OkHttpStreamDataSource`)**: `C.AUDIO_CONTENT_TYPE_SPEECH`, `C.WAKE_MODE_NETWORK`, silent `IMPORTANCE_LOW` channel (`epod_podcasts_playback_silent`), `BatteryOptimizationHelper` (MuditaOS K/DuraSpeed). Validate caller UID in `PlaybackService`, strip `COMMAND_SET_MEDIA_ITEM`/`COMMAND_CHANGE_MEDIA_ITEMS`. Enforce HTTPS non-private SSRF transport guard (`PodcastsTransportGuardInterceptor`) on API + stream requests. Track seeks via `onPositionDiscontinuity` (`DISCONTINUITY_REASON_SEEK`), upgrade streams to `.audio` on `onEpisodeDownloaded`/`play`/`seekTo`, serialize `play`/`seekTo` generation, keep position on `onPlayerError`; speeds `0.8x..2.0x`, skips `-15s`/`+30s`.
- **0 Hz Screen-Off**: `AudioPlayerController` writes SQLite checkpoints every 15s and `/sync/update_episode` every 60s with 0 UI ticks screen-off. `MainActivity` polls UI at `eInkPollIntervalMs` (5s E-Ink, 1s Non-E-Ink) only when `RESUMED`+`isScreenInteractive`+`isPlaying` on `NowPlaying`/`Chapters`.
- **Downloads & Chapters (`EpisodeDownloadManager`, `ChapterExtractor`)**: Sequential download to `filesDir/episodes/{uuid}.audio` via `.part`+`Range` (416 resets `.part`, 1.5 GB cap, 25% DB updates), then scans chapters+`onEpisodeDownloaded`. Tiers: JSON -> `BinaryMediaChapterParser` -> `ShowNotesParser` (`ChapterTextDecoding` UTF-8/Win-1252; repairs `U+FFFD` Tier 1).

## Navigation & Artwork
- **Nav**: `MainActivity` (edge-to-edge + `rememberDisplayCutoutState`, forwards `appliedHorizontalCutoutDp`), `QueueScreen` (PTR `isSyncing`, scroll-hide bar, `680.dp`, `shouldUseExpandedMiniPlayerBar`) <-> `NowPlayingScreen` (`520.dp`), `ChaptersScreen` <-> `NowPlayingScreen` <-> `DescriptionScreen` (`680.dp`).
- **Settings & Art (`SettingsScreen`, `MonochromeArtworkRepository`)**: `EInkSettingsScaffold` (8 launcher aliases, `AppRoute.UiFontPicker`, `rememberCustomFontFolderLauncher` `FONT FOLDER`), `MonochromeArtworkCache` (`.v2.png`/`.color.png`, `artworkGeneration`, offline fallback).
