# Podcasts (`com.epod.podcasts`)

A minimal, high-contrast E-Ink Android podcast player engineered for **Mudita Kompakt** (4.3" Carta 1300 `480 × 800 px`, MuditaOS K / API 31) and compatible Android E-Ink devices (`minSdk = 28`, `targetSdk = 34`, **zero Google Mobile Services**).

## Features & Architecture

- **Pocket Casts Up Next Queue Player**:
  - Sign in with Pocket Casts (`POST /user/login_pocket_casts`) with encrypted token storage (`EncryptedSharedPreferences` + Android Keystore fallback) and automatic OkHttp `Authenticator` refresh (`POST /user/token`).
  - Bidirectional local-first sync (`SyncCoordinator` + Room `sync_outbox`): tap-to-play bumps episodes to index `0` (`PLAY_NOW`), marks episodes played (`COMPLETED` + `UP_NEXT_REMOVE`), and reconciles remote playback positions.
  - **100% Auto-Download & Immediate Prune** (`EpisodeDownloadManager`): sequentially caches queued episodes to `filesDir/episodes/{uuid}.audio` with HTTP `Range` resume, and immediately deletes audio files when completed, marked played, or removed from Up Next.
- **Media3 Background Playback (`PlaybackService`)**:
  - `MediaSessionService` with `C.WAKE_MODE_NETWORK`, speech audio focus, silent `IMPORTANCE_LOW` notification channel (no ghost notification chimes), and automatic advance on episode completion.
  - Includes a 1-tap **Background Activity** exemption check in Settings (`Settings → Background Activity → Allow Background Activity`) for MuditaOS K / MediaTek DuraSpeed background audio survival.
- **3-Tier Chapters & Show Notes (`ChapterExtractor` & `ShowNotesParser`)**:
  - Resolves Podcasting 2.0 JSON chapters (`chapters_url` / inline `chapters`), embedded MP3 ID3v2 `CHAP` / MP4 `chpl` chapters (`BinaryMediaChapterParser`), and sanitized HTML show notes with tappable `mm:ss` / `hh:mm:ss` seek timestamps.
- **E-Ink & Mudita Kompakt Optimizations**:
  - **Strict 2-Token Palette**: Day (`#FFFFFF` / `#000000`) and Night Mode (`#000000` / `#FFFFFF`) via `EInkTheme`, with **zero animations, zero ripples, and zero overscroll glow**.
  - **Carta 1300 Monochrome Artwork (`RGB_565`)**: `MonochromeArtworkRepository` composites alpha over white, applies Rec. 601 luminance + a 16-gray-level S-curve (`960 × 960` max, `.v2.png` disk cache, `RGB_565` half-RAM decode), and keeps artwork non-inverted in Night Mode.
  - **2-Axis Sheet Navigation (`Up Next` ↕ (`Chapters` ↔ `Now Playing` ↔ `Description`))**:
    - `Up Next` (`QueueScreen`): excludes index `0` active episode from the list, renders viewport-filled uniform fixed-height cells with compact 2-block top-anchored rows and clean partial-page whitespace, supports pull-down-to-refresh (`Refreshing…` E-Ink toast), swipe-up or bottom `∧ Now:` bar to expand `Now Playing`, horizontal page flips, and top-bar `[x / y]` pill to jump back to page 1.
    - `Now Playing` (`NowPlayingScreen`): full-bleed edge-to-edge square cover art (`480×480 px` on `480×800`), inline `< chapter title >` skip chevrons when chapters exist, tap/drag seek bar, rounded `8.dp` `-15s` / `Play-Pause` / `+30s` transport, `∨ Now Playing` top bar with 3-state in-place speed selector strip and `Mark Played? [Yes] [No]` menus, and horizontal swipes to `Chapters` (right) or `Description` (left).
    - `Chapters` (`ChaptersScreen`) & `Description` (`DescriptionScreen`): `∨ Chapters` / `∨ Description` top bars (`EInkCollapseTopBar`), horizontal swipes back to `Now Playing` (and paged show notes inside `Description`), and vertical swipe-down or header tap straight back to `Up Next`.
  - **5-Second Awake-Only Progress Ticker**: Polls player position every 5s only while playing, resumed, and `PowerManager.isInteractive == true` (`0 Hz` when screen is off).
  - **Uniform Queue Grid & Height-Packed Paged Lists**: `Up Next` fills the available viewport with uniform fixed-height cells without scroll blur or bottom clipping, while Show Notes and Chapters measure exact line wraps via `TextMeasurer` (`EInkFormatters.paginateItemsByHeight`) to pack 1-line and 2-line items tightly.
  - **Dev Settings & Performance Diagnostics**: Includes an in-app `Small Screen Preview (480×800)` container (`KompaktPreview.kt`), `Storage` stats, and an on-device `Performance` readout (`Settings → Dev Settings` / `DevSettings`), alongside ART Baseline Profile (`assets/dexopt/baseline.prof` + `profileinstaller`), `<profileable android:shell="true" />`, non-blocking `Dispatchers.IO` container warmup, and `reportFullyDrawn()` TTFD reporting.

## Module Layout

```text
podcasts/
├── app/src/main/kotlin/com/epod/podcasts/
│   ├── api/        # PocketCastsApiClient, AuthStore, AuthInterceptorAndAuthenticator, PocketCastsModels
│   ├── data/       # Room DB, SyncCoordinator, EpisodeDownloadManager, ChapterExtractor, BinaryMediaChapterParser, ShowNotesParser, MonochromeArtworkRepository, AppPreferences, NetworkMonitor, SafeKey
│   ├── playback/   # PlaybackService (Media3), AudioPlayerController, BatteryOptimizationHelper
│   └── ui/         # PodcastsViewModel, theme/EInkTheme, components/ (EInkPrimitives, EInkIcons, EInkFormatters, KompaktPreview), screens/ (NowPlayingScreen, QueueScreen, ChaptersScreen, DescriptionScreen, SettingsScreen, DevSettings, LoginScreen)
└── scripts/
    ├── adb-common.sh      # Shared adb discovery and strict target connection/selection
    ├── adb-deploy.sh      # Build signed APK, install via adb, and launch MainActivity
    ├── perf-check.sh      # Cold start, dumpsys meminfo, gfxinfo jank, and 10s CPU benchmark
    └── publish-release.sh # Trigger GitHub Actions Obtainium release workflow
```

## Build, Test & Sideload

### Option 1: Fast Local Dev Loop (`adb` over USB, Wi-Fi, or Tailscale)

Requires `podcasts/keystore.properties` (or `EPOD_KEYSTORE_*` environment variables) so local builds use the exact same signing key as GitHub Releases—preventing `INSTALL_FAILED_UPDATE_INCOMPATIBLE` when switching between local `adb` builds and Obtainium updates.

```bash
# Build signed release APK (~5 MB R8-shrunk), install over adb, and launch
./podcasts/scripts/adb-deploy.sh

# Connect to a remote device (Wi-Fi / Tailscale) first (bare IPv4 defaults to :5555)
./podcasts/scripts/adb-deploy.sh 100.x.y.z:5555

# Fast unminified debug build (still signed with the shared epod key when present)
./podcasts/scripts/adb-deploy.sh --debug [ip:port]

# Benchmark cold start (min/median/max ms), PSS/Heap RAM, gfxinfo jank, and 10s CPU %
./podcasts/scripts/perf-check.sh [iterations] [ip:port]
```

### Option 2: 1-Tap Phone Updates via GitHub Releases + Obtainium

Releases are triggered **explicitly** (never automatically on regular `main` pushes):

- **CLI**:
  ```bash
  ./podcasts/scripts/publish-release.sh      # auto-increments +1 (v1 -> v2 -> v3 ...)
  ./podcasts/scripts/publish-release.sh 5    # optional explicit integer version (v5 -> podcasts-v5)
  ```
- **GitHub UI**: **Actions → Release Podcasts APK → Run workflow** (or push a tag `podcasts-v2`).

**Obtainium Configuration on Android / Mudita Kompakt**:
- **App Source URL**: `https://github.com/eddiehu/epod`
- **Filter Release Titles / Tags by Regular Expression**: `podcasts-v.*`
- **Filter APKs by Regular Expression**: `epod-podcasts-.*\.apk`
- **Private Repository**: Add a read-only GitHub Personal Access Token (`repo` / `contents: read`) in **Obtainium → Settings → GitHub PAT**.

### Run Unit Tests, Lint & Manual Gradle Build

```bash
cd podcasts
./gradlew testDebugUnitTest lintDebug assembleDebug
```

The debug APK is generated at `podcasts/app/build/outputs/apk/debug/app-debug.apk` (and signed release APKs at `podcasts/app/build/outputs/apk/release/app-release.apk`).

### Mudita Center & First-Launch Battery Optimization

1. **Via Mudita Center**: Open **Mudita Center → Sideload App** and select the signed APK (`app-release.apk` or `app-debug.apk`).
2. **Recommended First-Launch Step**:
   Open **Settings (`⚙`) → Background Activity → Allow Background Activity** to grant unrestricted battery optimization so playback continues uninterrupted with the screen locked.
