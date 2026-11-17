# Podcasts (`com.epod.podcasts`)

A minimal, high-contrast E-Ink Android podcast player engineered for **Mudita Kompakt** (4.3" Carta 1300 `480 × 800 px`, MuditaOS K / API 31) and compatible Android E-Ink devices (`minSdk = 28`, `targetSdk = 34`, **zero Google Mobile Services**).

## Features & Architecture

- **Pocket Casts Up Next Queue Player**:
  - Sign in with Pocket Casts (`POST /user/login_pocket_casts`) with encrypted token storage (`EncryptedSharedPreferences` + Android Keystore fallback) and automatic OkHttp `Authenticator` refresh (`POST /user/token`).
  - Bidirectional local-first sync (`SyncCoordinator` + Room `sync_outbox`): tap-to-play bumps episodes to index `0` (`PLAY_NOW`), marks episodes played (`COMPLETED` + `UP_NEXT_REMOVE`), and reconciles remote playback positions.
  - **100% Auto-Download & Immediate Prune** (`EpisodeDownloadManager`): sequentially caches queued episodes to `filesDir/episodes/{uuid}.audio` with HTTP `Range` resume, and immediately deletes audio files when completed, marked played, or removed from Up Next.
- **Media3 Background Playback (`PlaybackService`)**:
  - `MediaSessionService` with `C.WAKE_MODE_NETWORK`, speech audio focus, silent `IMPORTANCE_LOW` notification channel (no ghost notification chimes), and automatic advance on episode completion.
  - Includes a 1-tap Battery Optimization exemption check in Settings for MuditaOS K / MediaTek DuraSpeed background audio survival.
- **3-Tier Chapters & Show Notes (`ChapterExtractor`)**:
  - Resolves Podcasting 2.0 JSON chapters (`chapters_url` / inline `chapters`), embedded MP3 ID3v2 `CHAP` / MP4 `chpl` chapters, and sanitized HTML show notes with tappable `mm:ss` / `hh:mm:ss` seek timestamps.
- **E-Ink & Mudita Kompakt Optimizations**:
  - **Strict 2-Token Palette**: Day (`#FFFFFF` / `#000000`) and Night Mode (`#000000` / `#FFFFFF`) via `EInkTheme`, with **zero animations, zero ripples, and zero overscroll glow**.
  - **Carta 1300 Monochrome Artwork**: `MonochromeArtworkRepository` converts cover art using Rec. 601 luminance + a 16-gray-level S-curve and keeps artwork non-inverted in Night Mode.
  - **Zero-Scroll Now Playing (`480 × 800 px`)**: Flexible `weight(1f)` square cover art, tap/drag seek bar, `-15s` / `Play-Pause` / `+30s` transport, and a 3-state in-place bottom bar (Speed selector strip & `Mark Played? [Yes] [No]`).
  - **15-Second Awake-Only Progress Ticker**: Polls player position every 15s only while playing, resumed, and `PowerManager.isInteractive == true` (`0 Hz` when screen is off).
  - **Dynamic Paged Lists**: Queue, Show Notes, and Chapters compute page sizes from measured viewport bounds and flip pages instantly without scroll blur.

## Module Layout

```text
podcasts/app/src/main/kotlin/com/epod/podcasts/
├── api/        # PocketCastsApiClient, AuthStore, AuthInterceptorAndAuthenticator, DTOs
├── data/       # Room DB, SyncCoordinator, EpisodeDownloadManager, ChapterExtractor, MonochromeArtworkRepository
├── playback/   # PlaybackService (Media3), AudioPlayerController, BatteryOptimizationHelper
└── ui/         # EInkTheme, EInkPrimitives, PodcastsViewModel, NowPlaying, Queue, NotesChapters, Settings, Login
```

## Build, Test & Sideload

### Run Unit Tests, Lint & Build Debug APK

```bash
cd podcasts
./gradlew testDebugUnitTest lintDebug assembleDebug
```

The debug APK is generated at:
`podcasts/app/build/outputs/apk/debug/app-debug.apk`

### Install on Mudita Kompakt

1. **Via `adb`**:
   ```bash
   adb install -r podcasts/app/build/outputs/apk/debug/app-debug.apk
   ```
2. **Via Mudita Center**:
   Open **Mudita Center → Sideload App** and select `app-debug.apk`.
3. **Recommended First-Launch Step**:
   Open **Settings (`⚙`) → Background Audio (MuditaOS) → Allow Background Audio** to grant unrestricted battery optimization so playback continues uninterrupted with the screen locked.
