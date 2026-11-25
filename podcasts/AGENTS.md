# Podcasts (`com.epod.podcasts`) Agent Instructions

## Module Map (`podcasts/app/src/`)
- Shared dependency: `include(":core-eink")` -> `implementation(project(":core-eink"))` (`EInkTheme`, `EInkFontCatalog`, `CustomFontStore`, `EInkFontPicker`, `EInkPrimitives`, `EInkTextField`, `EInkPagination`, `EInkScrollable`, `EInkIcons`, `KompaktPreview`, `EInkSettingsScaffold`, `EInkDevSettingsScreen`, `PerformanceDiagnostics`, `ColdStartTracker`, `NetworkMonitor`, `LauncherIconManager`, `SafeKey`, `BoundedMemoryCache`, `MonochromeLuminanceConverter`, `MonochromeArtworkCache`, `ImageHeaderSniffer`, `EncryptedSharedPreferencesFactory`).
- Root (`main/`): `baseline-prof.txt`; `main/kotlin/com/epod/podcasts/`: `PodcastsApplication.kt`, `AppContainer.kt`, `MainActivity.kt`.
- `api/`: `AuthStore.kt`, `AuthInterceptorAndAuthenticator.kt`, `PocketCastsApiClient.kt`, `PocketCastsModels.kt`.
- `data/`: `PodcastsDatabase.kt`, `PodcastsEntities.kt`, `PodcastLocalStore.kt`, `SyncCoordinator.kt`, `EpisodeDownloadManager.kt`, `ChapterExtractor.kt`, `BinaryMediaChapterParser.kt`, `ChapterTextDecoding.kt`, `ShowNotesParser.kt`, `MonochromeArtworkRepository.kt`, `AppPreferences.kt`.
- `playback/`: `PlaybackService.kt`, `PlayerController.kt` (`AudioPlayerController`), `BatteryOptimizationHelper.kt`.
- `ui/`: `PodcastsViewModel.kt`, `components/` (`EInkFormatters`), `screens/` (`LoginScreen`, `QueueScreen`, `NowPlayingScreen`, `ChaptersScreen`, `DescriptionScreen`, `SettingsScreen`).
- `test/kotlin/com/epod/podcasts/`: `PocketCastsApiClientTest`, `ChapterExtractorAndShowNotesTest`, `data/AppPreferencesTest`, `EpisodeDownloadManagerTest`, `MonochromeArtworkRepositoryTest`, `data/PodcastsDatabaseSqliteTest`, `SyncCoordinatorTest`, `AudioPlayerControllerTest`, `PlaybackServiceTest`, `EInkFormattersTest`, `PodcastsViewModelTest`, `testutil/TestFakes`, `testutil/JdbcSupportSQLiteOpenHelper`.

## Pocket Casts Auth, Cold Start & Sync Invariants
- **Cold Start & Login Autofill (`AppContainer`, `MainActivity`, `LoginScreen`)**: Render `EInkBootstrapSplash` until `isCoreReadyFlow` completes background Keystore/Room/HTTP warm on `Dispatchers.IO`, then instantiate `PodcastsViewModel` and `reportFullyDrawn()`. `LoginScreen` wires `EInkAutofillType` (`EmailAddress`/`Username` + `Password` + `isPassword`) and `MainActivity` calls `AutofillManager.commit()` on `Login` -> signed-in route transition.
- **Token Refresh (`AuthInterceptorAndAuthenticator`)**: Synchronized `TokenRefreshAuthenticator` uses a double-checked lock on `POST /user/token`. Clear session **only** on HTTP 400/401/403; preserve tokens on transient `IOException`.
- **Account Isolation & SQLite Chunking**: `SyncCoordinator` tracks `sessionOwnerUserUuid` (`AppPreferences`) and wipes all local Room tables, downloaded audio, and artwork on logout or account switch; `RoomPodcastLocalStore` chunks `deleteOutboxEntries` and `deleteByUuids` by `SQLITE_MAX_BIND_PARAMS`.
- **Queue Index `0` Invariant**: Index `0` in `queued_episodes` is **always** the active Now Playing episode; `QueueScreen` renders `queue.drop(1)`.
  - `PLAY_NOW` bumps tapped episode to index `0` and shifts prior `0` to `1`.
  - `Mark Played` enqueues `EPISODE_MARK_PLAYED` + `UP_NEXT_REMOVE` and immediately deletes `.audio`/`.part` files + orphaned metadata/art.
- **Recomposition Guard (`PodcastsViewModel.mediaFlow`)**: Strip transient download/checkpoint fields from `nowPlayingEpisode` and index `0` timestamps from `queue` (`normalizeQueueForUi` / `normalizeNowPlayingForUi`) so 15s SQLite progress checkpoints never trigger UI recomposition storms.
- **Sync Cadence**: `MainActivity` runs 60s foreground queue reconciliation **only** while `RESUMED` + `isScreenInteractive`; `SyncCoordinator` skips redundant catalog fetches within `FULL_RECONCILE_TTL_MS` (5 min) when `up_next/sync` is unmodified.

## Playback, Downloads & Chapters Invariants
- **Media3 Service (`PlaybackService` + `AudioPlayerController`)**:
  - Configured with `C.AUDIO_CONTENT_TYPE_SPEECH`, `C.WAKE_MODE_NETWORK`, silent `IMPORTANCE_LOW` notification channel (`epod_podcasts_playback_silent`), and `BatteryOptimizationHelper` for MuditaOS K / DuraSpeed exemptions.
  - Validate caller UID in `PlaybackService` and strip `COMMAND_SET_MEDIA_ITEM` / `COMMAND_CHANGE_MEDIA_ITEMS` from external controllers.
  - Track external notification/Bluetooth seeks via `onPositionDiscontinuity` (`DISCONTINUITY_REASON_SEEK`), upgrade streams to local `.audio` files on `onEpisodeDownloaded`, `play`/`seekTo`, and stream `onPlayerError` while preserving exact player position; support speeds `0.8x..2.0x` and skips `-15s`/`+30s`.
- **Cadence Split (`0 Hz` Screen-Off)**: `AudioPlayerController` writes local SQLite checkpoints every 15s and remote `/sync/update_episode` every 60s without pushing UI ticks when screen-off. `MainActivity` polls UI position via `eInkPollIntervalMs` (`5s` E-Ink, `1s` Non-E-Ink) only while `RESUMED` + `isScreenInteractive` + `isPlaying` on `NowPlaying` or `Chapters`.
- **Downloads & Chapters (`EpisodeDownloadManager`, `ChapterExtractor`)**: Sequential download to `filesDir/episodes/{uuid}.audio` via `.part` + HTTP `Range` (`416` resets `.part`, `1.5 GB` max, `25%` DB updates), then scans embedded chapters + `onEpisodeDownloaded`. 3-tier chapters: Podcasting 2.0 JSON → `BinaryMediaChapterParser` → `ShowNotesParser` (`ChapterTextDecoding` UTF-8/Win-1252; clean audio repairs `U+FFFD` Tier 1).

## 2-Axis Navigation & Artwork
- **Vertical / Horizontal**: `QueueScreen` ↕ `NowPlayingScreen`, and `ChaptersScreen` (left) ↔ `NowPlayingScreen` (center) ↔ `DescriptionScreen` (right).
- **Settings & Artwork (`SettingsScreen`, `MonochromeArtworkRepository`)**: Uses `EInkSettingsScaffold` (wiring `AppRoute.UiFontPicker` + `rememberCustomFontFolderLauncher` `FONT FOLDER` actions) and `MonochromeArtworkCache` (`.v2.png` / `.color.png`, `artworkGeneration` invalidation, offline sibling fallback).
