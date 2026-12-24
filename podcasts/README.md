# Podcasts (`com.epod.podcasts`)

Minimal, high-contrast E-Ink Pocket Casts player built for **Mudita Kompakt** (`480 × 800 px`, MuditaOS K / API 31) and compatible Android E-Ink devices (`minSdk = 28`, `targetSdk = 34`, zero GMS).

## Highlights

- **Auth & Per-User Isolation**: Signs in to Pocket Casts (`POST /user/login_pocket_casts`) with automatic `POST /user/token` refresh, `EncryptedSharedPreferences` Keystore recovery, an ephemeral in-memory-only fallback (never plaintext on disk), and full local cache wipe on logout or account switch.
- **Podcasts Library, Feed, Up Next & Persistent Offline Cache**: Browse followed shows (`Podcasts` tab with `3 Cols` / `2 Cols` / `List` layouts, `A–Z` / `Recently Updated` sorting, and per-show `PodcastDetailScreen` with hero cover art, newest/oldest sort toggle, dynamic top-bar title, and archived episodes), recent releases (`Feed`), and `Up Next` (`queue.drop(1)`). Opened and backfilled show catalogs persist in Room SQLite (`podcast_catalogs` + `podcast_episodes`), so revisiting a show renders instantaneously offline without a loading spinner while silent foreground stale-while-revalidate (SWR) conditionally refreshes changed catalogs (`ETag` / `Last-Modified`, 24h window or on new Feed releases) and episode play state (20m window). Bidirectional Room `sync_outbox` pushes `PLAY_NOW`, `PLAY_NEXT`, `PLAY_LAST`, `UP_NEXT_REMOVE`, `UP_NEXT_REPLACE` (`action = 5` for drag/step reordering), `EPISODE_MARK_PLAYED`, and `EPISODE_MARK_UNPLAYED`. Sequentially auto-downloads 100% of queued episodes (`filesDir/episodes/{uuid}.audio` with HTTP `Range` resume), seamlessly upgrades active streams to local files, and immediately prunes completed/removed audio.
- **Episode Details & Direct Playback**: Tapping any episode in `Up Next`, `Feed`, or `PodcastDetail` opens `EpisodeDetailScreen` with hero show artwork, tappable podcast title, progress/status metadata, icon-only `Play`/`Pause` button above a 3-button glyph strip (`Play Next`, `Play Last`, `Remove` if queued or `Played`/`Unplayed`), and stacked `Details` + `Chapters (N)` with quick-jump navigation (tapping `Play` or any chapter/timestamp starts playback and opens `NowPlaying`).
- **Media3 Background Playback**: `PlaybackService` runs with `WAKE_MODE_NETWORK`, speech audio focus, silent `IMPORTANCE_LOW` notifications, automatic queue advance, external prev/next track controls (earbuds/AVRCP/lockscreen) remapped to `-15s`/`+30s` skips, a `MediaButtonReceiver` + 10-minute pause foreground grace window and playback resumption so Bluetooth earbud play/pause resumes reliably when paused or stopped, and an in-app **Background Activity** helper in Settings for MuditaOS K / MediaTek DuraSpeed survival.
- **3-Tier Chapters & Show Notes**: Resolves Podcasting 2.0 JSON chapters, embedded MP3 ID3v2 `CHAP` / MP4 `chpl` chapters, and sanitized HTML show notes with tappable `mm:ss` / `hh:mm:ss` seek links, backed by SQLite + a bounded in-memory show-notes LRU (`<= 3` shows, `<= 6 MB`).
- **E-Ink UI, ART Profile & Diagnostics**: Strict 2-token Day/Night palette (`#FFFFFF` / `#000000`, or opt-in tonal Light `White`/`Light`/`Sepia` and Dark `Black`/`Dark`/`Navy` themes when **Non E-Ink Mode** is enabled) with automatic device dark-theme switching (`Auto` / `Light` / `Dark`), zero animations/ripples/overscroll in E-Ink mode (while opt-in **Non E-Ink Mode** enables press feedback, pull-to-refresh/scroll-hide chrome, push/swipe-back navigation, animated sheets/toasts, swipe-commit list actions, drag-to-reorder `Up Next`, and a finger-tracking expandable player sheet), `960×960` max smoothstep S-curve `.v2.png` (or `.color.png` in **Non E-Ink Mode**) `RGB_565` artwork + `200px` `.sm.*` (`480px` `.sm480.*` on hi-DPI) thumbnails with device-RAM-tiered LRU caching and 7-day conditional artwork revalidation (non-inverted in Night Mode), adaptive & fallback mipmap launcher icons, `0 Hz` screen-off UI polling (`5s` E-Ink / `1s` Non E-Ink awake-only ticker on `NowPlaying`/`Chapters`), `app/src/main/baseline-prof.txt`, one-screen **Settings** (`E-Ink Mode`, **`Appearance >`** dedicated subpage with inline `Theme` segmented control (`Auto` / `Light` / `Dark`), Mudita Kompakt `Display Mode` defaulting to `Clear`, 3-column mini-page `Light Theme`/`Dark Theme` preview cards, and inline `App Icon` preview tiles, **`UI Font >`** with top-bar **`+`** custom font folder SAF importer, `Auto-Download`, `Background Activity`, `Account` / `Sign Out`, and **`Dev Settings >`**), and **Dev Settings** (`Small Screen Preview (480×800)`, `Camera Cutout`, `Mudita Kompakt` toggle + read-only `E-Ink Display` diagnostics, `Storage`, `Performance`).

## Navigation & Gestures

```text
Podcasts | Feed | Up Next (QueueScreen)
   └─ PodcastDetail ──► EpisodeDetail
                              ↕
Chapters (left) ↔ Now Playing (center) ↔ Description (right)
```

- **Podcasts | Feed | Up Next (`EInkBottomTabBar`)**: Switch between followed shows (`Podcasts`, with top-bar sliders opening `PodcastsSortAndViewSheet` for `SORT BY`, `LAYOUT`, and `SHOW TITLES`), recent releases (`Feed`, backed by `/user/new_releases` plus SQLite-backed infinite backfill from `podcast_episodes` as you scroll or page past the end), and `Up Next` (`queue.drop(1)`). Strict E-Ink mode uses uniform fixed-height paged grids/lists with horizontal page flips and a jump-to-page-1 pill (`[x / y]` on `Podcasts`/`Up Next`, `[Page N]` on `Feed`); **Non E-Ink Mode** uses continuous scrollable grids/lists with pull-to-refresh, scroll-collapsing top bars, and a `Feed` loading/retry footer. A pinned `PinnedNowPlayingBar` sits above the tab bar on `QueueScreen` and at the bottom of `PodcastDetail` (and drags 1:1 into `PodcastPlayerSheet` in **Non E-Ink Mode** across `Queue`, `PodcastDetail`, and `EpisodeDetail`).
- **Tap, Long-Press & Reorder Gestures**:
  - **Tap** on any episode in `Up Next`, `Feed`, or `PodcastDetail` opens `EpisodeDetailScreen`.
  - **Strict E-Ink Long-Press**: Opens `EInkInlineActionRow`. `Feed` & `PodcastDetail` show a `3×1` strip (`Play Now` | `Play Next` | `Play Last`). `Up Next` shows `[▲/▼]` (`40.dp` left gutter: tap moves ±1 and follows across pages while keeping the strip open; long-press `▲`/`▼` moves to `Play Next`/`Play Last` and dismisses with a toast) | `Play Now` | `Remove` | `[✕]`.
  - **Non-E-Ink Mode**: Long-press triggers **`Play Now`** directly (haptic, no menu); horizontal swipes trigger `Play Next` (short right), `Play Last` (deep right), and `Remove` (left on `Up Next`); `Up Next` rows include a right-edge **`≡` drag handle** for smooth vertical drag-to-reorder committing `UP_NEXT_REPLACE` on drop.
- **Now Playing, Chapters & Description**: Full-bleed `1:1` cover art (`480×480 px` on Kompakt), inline `< chapter >` skip chevrons, tap/drag seek bar, `-15s` / `Play-Pause` / `+30s` transport, speed selector, and 2-step `Mark Played? [Yes] [No]`. Swipe right for `Chapters` or left for `Description`; swipe/drag down or tap `∨` to collapse back to the active browse screen.

## Module Layout

```text
podcasts/
├── app/src/main/
│   ├── baseline-prof.txt      # ART Baseline Profile for cold-start optimization
│   └── kotlin/com/epod/podcasts/
│       ├── PodcastsApplication.kt, AppContainer.kt, MainActivity.kt
│       ├── api/               # PocketCastsApiClient, AuthStore, AuthInterceptorAndAuthenticator,
│       │                      # PocketCastsModels, PodcastsTransportGuardInterceptor
│       ├── data/              # PodcastsDatabase, PodcastsEntities, PodcastLocalStore, SyncCoordinator,
│       │                      # UpNextReconciler, PodcastFeedSyncHelper, FeedBackfillHelper,
│       │                      # EpisodeDownloadManager, ChapterExtractor, BinaryMediaChapterParser,
│       │                      # ChapterTextDecoding, ShowNotesParser, MonochromeArtworkRepository, AppPreferences
│       ├── playback/          # PlaybackService, PlayerController (AudioPlayerController),
│       │                      # PodcastAudioFocusManager, OkHttpStreamDataSource, BatteryOptimizationHelper
│       └── ui/                # PodcastsViewModel,
│                              # components/ (EInkFormatters, ArtworkTintExtractor),
│                              # screens/ (LoginScreen, QueueScreen, PodcastsGridTab,
│                              #           PodcastsSortAndViewSheet, PodcastDetailScreen,
│                              #           EpisodeDetailScreen, PinnedNowPlayingBar, QueueEpisodeRows,
│                              #           PagedEpisodeSlotList, PodcastPlayerSheet, NowPlayingScreen,
│                              #           ChaptersScreen, DescriptionScreen, SettingsScreen)
└── scripts/                   # adb-common.sh, adb-deploy.sh, perf-check.sh, publish-release.sh
```
Shared E-Ink UI (`EInkTheme`, `EInkPrimitives`, `EInkIcons`, `EInkBottomTabBar`, `EInkInlineActionRow`, `EInkSwipeActionRow`, `EInkCollapsibleChromeLayout`, `KompaktPreviewContainer`, `EInkSettingsScaffold`, `EInkDevSettingsScreen`), security, storage, monochrome luminance, and system utilities are imported from `:core-eink` (`../core-eink`).

## Build, Test & Sideload

### Option 1: Fast Local Dev Loop (`adb` over USB, Wi-Fi, or Tailscale)

Requires `podcasts/keystore.properties` (or `EPOD_KEYSTORE_*` env vars) so local builds share the GitHub Release signing key and avoid `INSTALL_FAILED_UPDATE_INCOMPATIBLE`:

```bash
./podcasts/scripts/adb-deploy.sh [--debug] [ip:port]     # Build signed APK, install, launch
./podcasts/scripts/perf-check.sh [iterations] [ip:port]   # Cold start, RAM PSS, gfxinfo, 10s CPU %
```

### Option 2: 1-Tap Updates via GitHub Releases + Obtainium

- **CLI / UI**: Run `./podcasts/scripts/publish-release.sh [version]` or **Actions → Release Podcasts APK → Run workflow** (tags `podcasts-vN`).
- **Obtainium**: Source `https://github.com/eddiehu/eink-apps` · Tag regex `podcasts-v.*` · APK regex `epod-podcasts-.*\.apk` (add a read-only GitHub PAT in Obtainium if the repo is private).

### Unit Tests, Lint & Manual Build

```bash
cd podcasts && ./gradlew testDebugUnitTest lintDebug assembleDebug
```

Outputs: `podcasts/app/build/outputs/apk/debug/app-debug.apk` and `podcasts/app/build/outputs/apk/release/app-release.apk`.

### Mudita Center & First-Launch Battery Optimization

1. **Mudita Center**: Open **Mudita Center → Sideload App** and select `app-release.apk` or `app-debug.apk`.
2. **First Launch**: Open **Settings (`⚙`) → Background Activity → Allow Background Activity** so playback survives screen lock on MuditaOS K.
