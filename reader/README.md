# Reader (`com.epod.reader`)

A minimal, high-contrast E-Ink Android Readwise Reader & Books e-reader engineered for **Mudita Kompakt** (4.3" Carta 1300 `480 × 800 px`, MuditaOS K / API 31) and compatible Android E-Ink devices (`minSdk = 28`, `targetSdk = 34`, **zero Google Mobile Services**).

## Features & Architecture

- **Readwise Reader & Books Sync (`SyncCoordinator` + Room `sync_outbox`)**:
  - Sign in with a Readwise access token (`GET /api/v2/auth/`, clipboard `[Paste]` helper) stored in `EncryptedSharedPreferences` with Android Keystore fallback.
  - **Reader REST v3** (`ReadwiseReaderApiClient`): incremental `updatedAfter` delta sync (with 24-hour full catalog reconciliation) for `Later` articles (`withHtmlContent=true`), `Archive` articles (metadata synced, full body fetched on tap), and downloadable EPUBs (`category=epub&withRawSourceUrl=true`).
  - **Readwise Books HTTP MCP** (`ReadwiseMcpClient` → `https://mcp2.readwise.io/mcp`): Streamable HTTP JSON-RPC 2.0 + SSE client (`books_list_books`, `books_create_books`, `books_update_books`, `books_create_sessions`) to filter out `finished` books, mark books finished, and post reading sessions.
  - **Download & Prune Policy** (`ContentDownloadManager`): auto-downloads 100% of `Later` articles (HTML + dithered inline images) and started Books (`readingProgress > 0%` or `currently_reading`); downloads `Archive` articles and unstarted `0%` Books on tap with HTTP `Range` resume; immediately prunes local files when an article is archived or a book is marked finished.
  - **Automatic Book Session Telemetry** (`ReadingSessionTracker`): tracks active book reading time only while `PowerManager.isInteractive == true`, pauses on screen lock or backgrounding, caps idle gaps at 3 minutes, splits sessions after >10 minute gaps, and discards sessions under 60 seconds.
- **Native `StaticLayout` Reflow & Pagination Engine**:
  - `MarkupTokenizer`, `HtmlBlockParser`, and `EpubParser` (container/OPF/spine/NCX/EPUB3 `<nav>` TOC + lazy on-demand inline image extraction) normalize articles and EPUBs into a unified `DocBlock` AST.
  - `PageLayoutEngine` backed by `AndroidStaticLayoutMeasurer` (Android's C++ **Minikin** `StaticLayout` with `BREAK_STRATEGY_HIGH_QUALITY`, `JUSTIFICATION_MODE_INTER_WORD`, `HYPHENATION_FREQUENCY_NORMAL`) paginates off the main thread (`Dispatchers.Default`), guarantees zero clipped half-lines, reserves footer space on the final page for inline completion actions, and anchors reading position by normalized character offset (`0.0`–`1.0`) across font/margin reflows.
- **E-Ink & Mudita Kompakt `480×800` UI**:
  - **Strict 2-Token Palette**: Day (`#FFFFFF` / `#000000`) and Night Mode (`#000000` / `#FFFFFF`) via `EInkTheme`, with **zero animations, zero ripples, and zero overscroll glow**.
  - **Carta 1300 Monochrome Artwork (`RGB_565`)**: `MonochromeArtworkRepository` composites alpha over white, applies Rec. 601 luminance + a 16-gray-level S-curve (`.v2.png` disk cache, lazy EPUB inline image transcoding, `RGB_565` half-RAM decode), and never photo-inverts book covers or inline images in Night Mode.
  - **Home Screen**: contextual top bar (`Later | Archive` toggle on `Articles`, `Books (N)` on `Books`, `[x / y]` jump-to-page-1 pill, `⚙` Settings), fixed **6 equal-height article rows** per page, fixed **`2×2` `2:3` cover grid** for active Books, pull-down-to-refresh, horizontal swipe flips, hardware Volume Up/Down page turns, and full-width bottom `Articles | Books` tab bar.
  - **Immersive Reading Screen**: extends the page background seamlessly into display cutouts without rendering text there, hides the OS status bar while reading and reveals it alongside the top overlay on tap; tap left/right thirds, swipe, or press **Volume Up / Volume Down** to turn pages; tap center third (or swipe down) for the minimal top overlay (`< Back`, `TOC` on Books, `Aa` live-preview formatting sheet with bundled `Noto Serif`, `Noto Sans`, and `Hack` mono fonts, and 2-step `CheckmarkGlyph` confirmation); inserts chapter page breaks for Books; tappable 1-line `tnum` bottom status strip cycling pages/time left in book and chapter.
  - **Dev Settings & Diagnostics**: in-app `Small Screen Preview (480×800)` container (`KompaktPreview.kt`), storage breakdown + `Clear Unpinned Cache`, on-device `Performance` readout, `<profileable android:shell="true" />`, non-blocking `Dispatchers.IO` container warmup, and `reportFullyDrawn()` TTFD reporting.

## Module Layout

```text
reader/
├── app/src/main/
│   ├── res/font/              # Bundled Google Noto Serif, Noto Sans, Hack (mono)
│   └── kotlin/com/epod/reader/
│       ├── api/               # ReadwiseReaderApiClient, ReadwiseMcpClient, AuthStore (TokenStorage), ReadwiseModels
│       ├── data/              # ReaderDatabase (+ sync_outbox), SyncCoordinator, ContentDownloadManager,
│       │                      # ReadingSessionTracker, MonochromeArtworkRepository, AppPreferences, NetworkMonitor
│       ├── engine/            # MarkupTokenizer, HtmlBlockParser, EpubParser, PageLayoutEngine,
│       │                      # AndroidStaticLayoutMeasurer, ReaderFormatting, DocModels, SafeKey
│       └── ui/                # ReaderViewModel, theme/ (EInkTheme),
│                              # components/ (EInkPrimitives, EInkIcons, EInkFormatters, KompaktPreview),
│                              # screens/ (Login, Home, Reader, Toc, FormattingSheet, Settings, DevSettings)
└── scripts/
    ├── adb-common.sh          # Shared adb discovery and strict target connection/selection
    ├── adb-deploy.sh          # Build signed APK, install via adb, and launch MainActivity
    ├── perf-check.sh          # Cold start, dumpsys meminfo, gfxinfo jank, and 10s CPU benchmark
    └── publish-release.sh     # Trigger GitHub Actions Obtainium release workflow
```

## Build, Test & Sideload

### Option 1: Fast Local Dev Loop (`adb` over USB, Wi-Fi, or Tailscale)

Requires `reader/keystore.properties` (or `EPOD_KEYSTORE_*` environment variables) so local builds use the same signing key as GitHub Releases—preventing `INSTALL_FAILED_UPDATE_INCOMPATIBLE` when switching between local `adb` builds and Obtainium updates.

```bash
# Build signed release APK, install over adb, and launch
./reader/scripts/adb-deploy.sh

# Connect to a remote device (Wi-Fi / Tailscale) first (bare IPv4 defaults to :5555)
./reader/scripts/adb-deploy.sh 100.x.y.z:5555

# Fast unminified debug build (still signed with the shared epod key when present)
./reader/scripts/adb-deploy.sh --debug [ip:port]

# Benchmark cold start (min/median/max ms), PSS/Heap RAM, gfxinfo jank, and 10s CPU %
./reader/scripts/perf-check.sh [iterations] [ip:port]
```

### Option 2: 1-Tap Phone Updates via GitHub Releases + Obtainium

Releases are triggered **explicitly** (never automatically on regular `main` pushes):

- **CLI**:
  ```bash
  ./reader/scripts/publish-release.sh      # auto-increments +1 (v1 -> v2 -> v3 ...)
  ./reader/scripts/publish-release.sh 5    # optional explicit integer version (v5 -> reader-v5)
  ```
- **GitHub UI**: **Actions → Release Reader APK → Run workflow** (or push a tag `reader-v2`).

**Obtainium Configuration on Android / Mudita Kompakt**:
- **App Source URL**: `https://github.com/eddiehu/epod`
- **Filter Release Titles / Tags by Regular Expression**: `reader-v.*`
- **Filter APKs by Regular Expression**: `epod-reader-.*\.apk`
- **Private Repository**: Add a read-only GitHub Personal Access Token (`repo` / `contents: read`) in **Obtainium → Settings → GitHub PAT**.

### Run Unit Tests, Lint & Manual Gradle Build

```bash
cd reader
./gradlew testDebugUnitTest lintDebug assembleDebug
```

The debug APK is generated at `reader/app/build/outputs/apk/debug/app-debug.apk` (and signed release APKs at `reader/app/build/outputs/apk/release/app-release.apk`).
