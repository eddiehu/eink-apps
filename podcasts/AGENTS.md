# Podcasts (`com.epod.podcasts`)

Pocket Casts Up Next queue player depending on `:core-eink` (`core-eink/AGENTS.md`) and `:core-common` (`core-common/AGENTS.md`).

## Map (`podcasts/app/src/main/kotlin/com/epod/podcasts/`)
- Root: `PodcastsApplication`, `AppContainer` (DI + async prewarm), `MainActivity` (root shell & polling cadence), `baseline-prof.txt`.
- `api/`: Encrypted Pocket Casts auth store, bearer/refresh interceptor & authenticator, API client/models, and strict public-HTTPS transport guard (`AuthStore`, `PocketCastsApiClient`, `PodcastsTransportGuardInterceptor`).
- `data/db/`: Room v5 schema, entities, local store, and app preferences (`PodcastsDatabase`, `PodcastLocalStore`, `AppPreferences`).
- `data/sync/`: Sync orchestration, Up Next reconciliation, feed sync & keyset SQLite backfill, and catalog models (`SyncCoordinator`, `UpNextReconciler`, `PodcastFeedSyncHelper`, `FeedBackfillHelper`).
- `data/media/`: Offline episode downloader, 3-tier chapter extraction (JSON / ID3 / MP4 / HTML), show-notes parser, and monochrome artwork repo (`EpisodeDownloadManager`, `ChapterExtractor`, `ShowNotesParser`, `MonochromeArtworkRepository`).
- `playback/`: Media3 foreground service, audio player controller, ExoPlayer adapter, speech audio-focus manager, guarded OkHttp stream source, and battery helper (`PlaybackService`, `PlayerController`, `OkHttpStreamDataSource`).
- `ui/`: `PodcastsViewModel`, UI models, show detail controller, and Now Playing artwork coordinator (`PodcastsViewModel`, `PodcastDetailController`).
- `ui/components/`: Duration/date formatters and artwork tint extraction (`EInkFormatters`, `ArtworkTintExtractor`).
- `ui/screens/queue/`: Queue scaffold, `Podcasts`/`Feed`/`Up Next` tab bodies, drag-reorder, grid/list rows, and sort/view sheet (`QueueScreen`, `QueueTabBodies`, `UpNextDragReorder`, `PagedEpisodeSlotList`).
- `ui/screens/player/`: Now Playing screen, expandable Tonal sheet / E-Ink host, pinned bar, chapters, and description views (`PodcastPlayerSheet`, `NowPlayingScreen`, `ChaptersScreen`, `DescriptionScreen`).
- `ui/screens/detail/`: Podcast show detail and episode detail screens (`PodcastDetailScreen`, `EpisodeDetailScreen`).
- `ui/screens/settings/`: Login and settings screens (`LoginScreen`, `SettingsScreen`).
- `test/`: Unit, SQLite, Robolectric Compose UI, and Roborazzi tests (`PodcastsKompaktScreenshotTest`).

## Invariants
- **Cold Start & Auth**: `EInkBootstrapSplashHost` warms Keystore/Room/HTTP while `!isCoreReadyFlow`. `TokenRefreshAuthenticator` clears session on 400/401/403 and preserves it on `IOException`. `SameOriginOnlyTag` blocks 307/308 POST redirects.
- **Session Isolation & Sync (Room v5)**: `SyncCoordinator` enforces lock order `syncMutex -> localMutationMutex -> podcastDetailCacheLock` and tracks `sessionOwnerUserUuid` + `sessionEpoch`. Sign-out/4xx/account-switch wipes all user tables, LRUs, and caches. Queue index 0 is Now Playing; `Up Next` displays `queue.drop(1)`. `UP_NEXT_REPLACE` (action 5) coalesces `UP_NEXT_*` outbox mutations and replays `clientModifiedMs ASC, id ASC`; `moveUpNextEpisodeBy`/`reorderUpNext` preserve index 0 and abort on divergence. Show detail renders `getCachedPodcastDetailInstant` (8-show / 3m LRU) + SWR revalidation (24h / `isDirty` / `ETag`).
- **Playback, 0 Hz Screen-Off & Downloads**: Media3 `PlaybackService` uses speech focus (`willPauseWhenDucked = true`), `WAKE_MODE_LOCAL`/`.NETWORK`, `IMPORTANCE_LOW`, 10m grace (`-15s`/`+30s`), SSRF guard, and `0.8x..2.0x` speed. Progress syncs every 15s to SQLite and 60s remotely (0 off-screen); `MainActivity` polls 5s/1s only on `NowPlaying`/`Chapters` while `RESUMED` + interactive + playing. Downloads write `episodes/{uuid}.audio` via `.part` + `If-Range` (1.5/2 GB cap, 512 MB floor). `ChapterExtractor` caches <= 3 shows / <= 6 MB LRU (`AtomicLong` generation guard, cleared on `trimMemory`).
- **Navigation, Gestures & Artwork**: `browseStack` (`Queue`, `PodcastDetail`, `EpisodeDetail`) + overlay routes (`NowPlaying`/`Chapters`/`Description`, `Settings`/*). Tonal wraps `browseStack` in `PodcastPlayerSheetHost`; E-Ink uses `EInkPlayerHost` + `PinnedNowPlayingBar`. Long-press uses E-Ink 3×1 inline row (`[▲/▼]` on `Up Next`); Tonal uses swipe `Next`/`Last`/`Remove` + drag handle (`≡`). Artwork uses `.v2.png`/`.color.png` + `.sm.*`/`.sm480.*` with 7d SWR, `1.dp` border, and never photo-inverts in Night Mode.
- **Verify**: `./scripts/verify.sh podcasts` (`--unit --lint --screenshots`).
