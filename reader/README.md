# Reader (`com.epod.reader`)

Minimal, high-contrast E-Ink Readwise Reader & Books e-reader built for **Mudita Kompakt** (`480 × 800 px`, MuditaOS K / API 31) and compatible Android E-Ink devices (`minSdk = 28`, `targetSdk = 34`, zero GMS).

## Highlights

- **Secure Auth & Ephemeral Fallback**: Signs in with a Readwise token (`GET /api/v2/auth/`) via an unmasked input field with system paste and `[Paste]`. Tokens live in `EncryptedSharedPreferences` with automatic Keystore recovery and an ephemeral in-memory-only fallback (never written as plaintext to disk).
- **Dual Readwise Sync & Offline Policy**: Syncs `Later`, `Archive`, and downloadable EPUBs via Reader REST v3, plus Books shelves and reading sessions via Readwise Books HTTP MCP (`https://mcp2.readwise.io/mcp`, JSON-RPC 2.0 + SSE).
  - Auto-downloads 100% of `Later` articles, started Books (`>0%` or `currently_reading`), and cover art for all active Books.
  - Fetches `Archive` bodies and unstarted (`0%`) `.epub` files on tap with HTTP `Range` resume and automatic S3 pre-signed URL refresh; prunes local files immediately when archived or marked finished.
  - Shows a 5-second sync/download progress banner on Home (`0 Hz` when idle).
- **Native `StaticLayout` Reflow & Pagination**: Tokenizes HTML/EPUB into unified blocks (`MarkupTokenizer`, `HtmlBlockParser`, `EpubParser`) and paginates off the main thread using Android's C++ Minikin `StaticLayout` (`Noto Serif`, `Noto Sans`, `Hack` mono).
  - Applies a `0.9em` first-line indent to body paragraphs; left-aligned by default with optional inter-word justification and hyphenation when `Justify` is enabled.
  - Renders full-width dithered inline images with centered captions, EPUB spine chapter breaks, normalized character-offset anchoring across reflows, and reserved final-page footer space for 2-step completion actions.
- **Reading Pace & Session Telemetry**: Adaptive character-based pace (`ReadingPaceTracker`) powers tappable `page x / y` and chapter/book time-left footer counters; `ReadingSessionTracker` records active awake screen time (`3m` idle cap, `>10m` session split, `<60s` discard).
- **Carta 1300 E-Ink UI & Settings**: Strict 2-token Day/Night palette (`#FFFFFF` / `#000000`), zero animations/ripples/overscroll, Rec. 601 + smoothstep S-curve monochrome `.v2.png` `RGB_565` artwork (lazy per-page EPUB inline transcoding, non-inverted in Night Mode), adaptive & fallback mipmap launcher icons with a White/Black toggle, and one-screen **Settings (`⚙`)** (Night Mode, Launcher Icon White/Black, Auto-Download network, Readwise Books Feed, Storage + **`Clear Unpinned Cache`**, `Dev Settings`, Sign Out). **Dev Settings** houses `Small Screen Preview (480×800)`, `Storage` breakdown, and `Performance` diagnostics.

## Controls & Reading Experience

- **Home (`Articles` / `Books`)**: Fixed 6-row article pages (`Later | Archive`) or `2×2` cover grid (`Books (N)`), pull-down refresh, swipe or **Volume Up/Down** page flips, and `[x / y]` pill to jump to page 1.
- **Reader Screen**: Extends page background seamlessly into display cutouts and hides the status bar while reading; tap left/right thirds, swipe, or press **Volume Up/Down** to turn pages; tap center or swipe down to reveal the status bar and top overlay (`< Back`, `TOC`, `Aa` live-preview formatting, 2-step `CheckmarkGlyph` completion).

## Module Layout

```text
reader/
├── app/src/main/
│   ├── res/font/              # Bundled Noto Serif, Noto Sans, Hack (mono)
│   └── kotlin/com/epod/reader/
│       ├── ReaderApplication.kt, AppContainer.kt, MainActivity.kt, PerformanceDiagnostics.kt
│       ├── api/               # ReadwiseReaderApiClient, ReadwiseMcpClient, AuthStore, ReadwiseModels
│       ├── data/              # ReaderDatabase (+ sync_outbox), SyncCoordinator, ContentDownloadManager,
│       │                      # ReadingPaceTracker, ReadingSessionTracker, MonochromeArtworkRepository,
│       │                      # AppPreferences, LauncherIconManager, NetworkMonitor
│       ├── engine/            # MarkupTokenizer, HtmlBlockParser, EpubParser, PageLayoutEngine,
│       │                      # AndroidStaticLayoutMeasurer, ReaderFormatting, DocModels, SafeKey
│       └── ui/                # ReaderViewModel, theme/EInkTheme,
│                              # components/ (EInkPrimitives, EInkIcons, EInkFormatters, KompaktPreview),
│                              # screens/ (LoginScreen, HomeScreen, ReaderScreen, TocScreen,
│                              #           FormattingSheet, SettingsScreen, DevSettingsScreen)
└── scripts/                   # adb-common.sh, adb-deploy.sh, perf-check.sh, publish-release.sh
```

## Build, Test & Sideload

### Option 1: Fast Local Dev Loop (`adb` over USB, Wi-Fi, or Tailscale)

Requires `reader/keystore.properties` (or `EPOD_KEYSTORE_*` env vars) so local builds share the GitHub Release signing key and avoid `INSTALL_FAILED_UPDATE_INCOMPATIBLE`:

```bash
./reader/scripts/adb-deploy.sh [--debug] [ip:port]     # Build signed APK, install, launch
./reader/scripts/perf-check.sh [iterations] [ip:port]   # Cold start, RAM PSS, gfxinfo, 10s CPU %
```

### Option 2: 1-Tap Updates via GitHub Releases + Obtainium

- **CLI / UI**: Run `./reader/scripts/publish-release.sh [version]` or **Actions → Release Reader APK → Run workflow** (tags `reader-vN`).
- **Obtainium**: Source `https://github.com/eddiehu/epod` · Tag regex `reader-v.*` · APK regex `epod-reader-.*\.apk` (add a read-only GitHub PAT in Obtainium if the repo is private).

### Unit Tests, Lint & Manual Build

```bash
cd reader && ./gradlew testDebugUnitTest lintDebug assembleDebug
```

Outputs: `reader/app/build/outputs/apk/debug/app-debug.apk` and `reader/app/build/outputs/apk/release/app-release.apk`.
