# Podcasts (`com.epod.podcasts`)

Minimal, high-contrast E-Ink Pocket Casts player built for **Mudita Kompakt** (`480 × 800 px`, MuditaOS K / API 31) and compatible Android E-Ink devices (`minSdk = 28`, `targetSdk = 34`, zero GMS).

## Highlights

- **Auth & Per-User Isolation**: Signs in to Pocket Casts (`POST /user/login_pocket_casts`) with automatic `POST /user/token` refresh, `EncryptedSharedPreferences` Keystore recovery, an ephemeral in-memory-only fallback (never plaintext on disk), and full local cache wipe on logout or account switch.
- **Feed, Up Next & Offline Cache**: Bidirectional Room `sync_outbox` pushes `PLAY_NOW` (bumps tapped episode to queue index `0`), `PLAY_NEXT`, `PLAY_LAST`, `UP_NEXT_REMOVE`, and `Mark Played` (completes + removes from Up Next). Sequentially auto-downloads 100% of queued episodes (`filesDir/episodes/{uuid}.audio` with HTTP `Range` resume), seamlessly upgrades active streams to local files, and immediately prunes completed/removed audio.
- **Media3 Background Playback**: `PlaybackService` runs with `WAKE_MODE_NETWORK`, speech audio focus, silent `IMPORTANCE_LOW` notifications, automatic queue advance, external prev/next track controls (earbuds/AVRCP/lockscreen) remapped to `-15s`/`+30s` skips, a `MediaButtonReceiver` + 10-minute pause foreground grace window and playback resumption so Bluetooth earbud play/pause resumes reliably when paused or stopped, and an in-app **Background Activity** helper in Settings for MuditaOS K / MediaTek DuraSpeed survival.
- **3-Tier Chapters & Show Notes**: Resolves Podcasting 2.0 JSON chapters, embedded MP3 ID3v2 `CHAP` / MP4 `chpl` chapters, and sanitized HTML show notes with tappable `mm:ss` / `hh:mm:ss` seek links.
- **E-Ink UI, ART Profile & Diagnostics**: Strict 2-token Day/Night palette (`#FFFFFF` / `#000000`, or opt-in tonal Light `White`/`Light`/`Sepia` and Dark `Black`/`Dark`/`Navy` themes when **Non E-Ink Mode** is enabled) with automatic device dark-theme switching (`Auto` / `Off` / `On`), zero animations/ripples/overscroll in E-Ink mode (while opt-in **Non E-Ink Mode** enables press feedback, pull-to-refresh/scroll-hide chrome, push/swipe-back navigation, animated sheets/toasts, swipe-commit list actions with animated mutations, and a finger-tracking expandable player sheet), `960×960` max smoothstep S-curve `.v2.png` (or resized `.color.png` when **Non E-Ink Mode** is enabled in Settings) `RGB_565` artwork (non-inverted in Night Mode) with queued show-art prefetch, JPEG fallback, corrupt-cache recovery, and automatic reconnect/sync retries, adaptive & fallback mipmap launcher icons (Settings groups options with `1.dp` dividers into Appearance — 1-tap **E-Ink Mode** switch, `Dark Mode`, adaptive swatch-equipped `Light Theme`/`Dark Theme` when E-Ink Mode is Off, `App Icon` with 2-column 6-style Non E-Ink swatches (`White`/`Black`/`Blue`/`Navy`/`Red`/`Green`) when E-Ink Mode is Off, `UI Font` full-page picker across 12 built-in (9 bundled + 3 System) + custom fonts with `Size` (`85%–140%`) and `Serif | Sans | Mono`, and `Font Folder` SAF `.ttf`/`.otf` importer — Sync/App — `Auto-Download`, `Background Activity` — and `Account` / `Dev Settings`), `0 Hz` screen-off UI polling (`5s` E-Ink / `1s` Non E-Ink awake-only ticker while playing), `app/src/main/baseline-prof.txt`, and **Dev Settings** (`Small Screen Preview (480×800)` dropdown, Mudita Kompakt `E-Ink Display Mode` defaulting to `Clear`, `Storage`, `Performance`).

## 2-Axis Navigation & Controls

```text
        Feed | Up Next (QueueScreen)
                      ↕
Chapters (left) ↔ Now Playing (center) ↔ Description (right)
```

- **Feed & Up Next (`EInkBottomTabBar`)**: Switch between recent releases (`Feed`, showing `feed_episodes` with `Played`/`Queued`/`Playing` status) and `Up Next` (`queue.drop(1)`, excluding index `0` active episode) in uniform fixed-height paged cells with zero scroll blur (or continuous scrollable lists with pull-to-refresh, animated list mutations, and scroll-collapsing top bar when **Non E-Ink Mode** is enabled), horizontal page flips, `[x / y]` jump-to-page-1 pill (E-Ink mode), long-press `EInkInlineActionRow` strips in E-Ink mode or finger-tracking swipe-commit row actions in **Non E-Ink Mode** (right short = `Play Next`, right deep = `Play Last`, plus left = `Remove` on `Up Next`), and a pinned swipe-up Now Playing bar (compact `46.dp` on Kompakt, expanding to `72.dp` with `50.dp` artwork, episode + show subtitle, top progress bar, and `44.dp` Play/Pause on phones/tablets; drags 1:1 into `PodcastPlayerSheet` in **Non E-Ink Mode**).
- **Now Playing**: Full-bleed `1:1` cover art (`480×480 px` on Kompakt), inline `< chapter >` skip chevrons, tap/drag seek bar, `-15s` / `Play-Pause` / `+30s` transport, speed selector, and 2-step `Mark Played? [Yes] [No]`.
- **Chapters & Description**: Swipe right from `Now Playing` for `Chapters`, or left for `Description` (height-packed paged show notes with `Prev`/`Next` controls in E-Ink mode, or a 3-pane `HorizontalPager` with a 3-dot indicator and vertically scrollable `Chapters` and `Description` panes in **Non E-Ink Mode**); swipe/drag down or tap the `∨` header to return to `Up Next`.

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
│       │                      # EpisodeDownloadManager, ChapterExtractor, BinaryMediaChapterParser,
│       │                      # ChapterTextDecoding, ShowNotesParser, MonochromeArtworkRepository, AppPreferences
│       ├── playback/          # PlaybackService, PlayerController (AudioPlayerController),
│       │                      # OkHttpStreamDataSource, BatteryOptimizationHelper
│       └── ui/                # PodcastsViewModel,
│                              # components/ (EInkFormatters),
│                              # screens/ (LoginScreen, QueueScreen, PinnedNowPlayingBar,
│                              #           QueueEpisodeRows, PagedEpisodeSlotList, PodcastPlayerSheet,
│                              #           NowPlayingScreen, ChaptersScreen, DescriptionScreen, SettingsScreen)
└── scripts/                   # adb-common.sh, adb-deploy.sh, perf-check.sh, publish-release.sh
```
Shared E-Ink UI (`EInkTheme`, `EInkPrimitives`, `EInkIcons`, `EInkBottomTabBar`, `EInkInlineActionRow`, `EInkCollapsibleChromeLayout`, `KompaktPreviewContainer`, `EInkSettingsScaffold`, `EInkDevSettingsScreen`), security, storage, monochrome luminance, and system utilities are imported from `:core-eink` (`../core-eink`).

## Build, Test & Sideload

### Option 1: Fast Local Dev Loop (`adb` over USB, Wi-Fi, or Tailscale)

Requires `podcasts/keystore.properties` (or `EPOD_KEYSTORE_*` env vars) so local builds share the GitHub Release signing key and avoid `INSTALL_FAILED_UPDATE_INCOMPATIBLE`:

```bash
./podcasts/scripts/adb-deploy.sh [--debug] [ip:port]     # Build signed APK, install, launch
./podcasts/scripts/perf-check.sh [iterations] [ip:port]   # Cold start, RAM PSS, gfxinfo, 10s CPU %
```

### Option 2: 1-Tap Updates via GitHub Releases + Obtainium

- **CLI / UI**: Run `./podcasts/scripts/publish-release.sh [version]` or **Actions → Release Podcasts APK → Run workflow** (tags `podcasts-vN`).
- **Obtainium**: Source `https://github.com/eddiehu/epod` · Tag regex `podcasts-v.*` · APK regex `epod-podcasts-.*\.apk` (add a read-only GitHub PAT in Obtainium if the repo is private).

### Unit Tests, Lint & Manual Build

```bash
cd podcasts && ./gradlew testDebugUnitTest lintDebug assembleDebug
```

Outputs: `podcasts/app/build/outputs/apk/debug/app-debug.apk` and `podcasts/app/build/outputs/apk/release/app-release.apk`.

### Mudita Center & First-Launch Battery Optimization

1. **Mudita Center**: Open **Mudita Center → Sideload App** and select `app-release.apk` or `app-debug.apk`.
2. **First Launch**: Open **Settings (`⚙`) → Background Activity → Allow Background Activity** so playback survives screen lock on MuditaOS K.
