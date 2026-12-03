# Reader (`com.epod.reader`)

Minimal, high-contrast E-Ink multi-backend RSS, Read-Later & Books e-reader (Readwise Reader, Feedbin v2, and Google Reader API) built for **Mudita Kompakt** (`480 × 800 px`, MuditaOS K / API 31) as well as large-screen Android tablets, foldables, and phones (`minSdk = 28`, `targetSdk = 34`, zero GMS).

## Highlights

- **Secure Multi-Account Store & Onboarding**: Boots straight onto `Home` with per-tab onboarding for any unconfigured tab (`Feed`, `Later`, `Books`), plus **Settings → Accounts** to bind accounts independently per tab (`Readwise`, `Feedbin`, or `Google Reader` for `Feed`; `Readwise` or `Feedbin Pages` for `Later`; `Readwise` for `Books`), re-authenticate expired credentials, or sign out. Tokens and account records live in `EncryptedSharedPreferences` with automatic Keystore recovery and an ephemeral in-memory-only fallback (never written as plaintext to disk). `StrictTransportGuardInterceptor` enforces HTTPS for all public servers and redirects while allowing local LAN/homelab HTTP solely for registered private-network Google Reader instances (`FreshRSS`, `BazQux`, `Miniflux`, `The Old Reader`, `Custom`).
- **Per-Tab Backend Sync & Offline Policy**:
  - **Readwise**: Syncs `Feed` (30-day rolling initial metadata-only window + 4-hour Wi-Fi background sync), `Later`, `Archive` (initial 200 items), and downloadable EPUBs via Reader REST v3, plus Books shelves and reading sessions via Readwise Books HTTP MCP (`https://mcp2.readwise.io/mcp`, JSON-RPC 2.0 + SSE), lazily paging older `Feed` (`Seen`) and `Archive` history on boundary scroll. After initial bootstrap (or manual force-full sync), routine 24h syncs full-sweep `Later` and `Books` while keeping `Feed` and `Archive` incremental; manual syncs, Books-tab foreground checks, new-EPUB deltas, and confirmed-404 open/download attempts also reconcile deleted books immediately.
  - **Feedbin v2**: Syncs RSS `Feed` subscriptions/entries (with custom feed titles and `Pages` feed isolation) and `Later` via Feedbin Pages (`POST /v2/pages.json`, `unread` → `Later`, `read` → `Archive`, `Archive` pagination, and starring), plus on-demand manual **Fetch Full Article** (`extracted_content_url` with zero off-origin auth exposure).
  - **Google Reader API (`Feed`)**: Supports `FreshRSS`, `BazQux`, `Miniflux`, `The Old Reader`, and `Custom` servers (`ClientLogin` auth with transparent `401` refresh, write token caching, `edit-tag` read/star sync, and `continuation` history paging).
  - Auto-downloads 100% of `Later` articles, active `Reading` Books, and cover art for all Books (using bounded HTTP `Range` OPF metadata sniffs for un-downloaded Books with zero off-origin auth exposure).
  - Caches inline RSS `Feed` HTML offline during sync under a partitioned `500`-doc / `14`-day cache budget (independent of the `25`-doc / `7`-day unpinned cache for `Archive`, non-reading `Books`, and Readwise `Feed`, without eager image storms); preserves manually fetched full-text articles across subsequent RSS syncs; fetches `Archive` bodies and `Want to Read` or finished `.epub` files on tap with HTTP `Range` resume and automatic S3 pre-signed URL refresh; prunes local `.epub`/HTML content immediately when archived or marked `Finished`/`Did Not Finish` while retaining book covers.
  - Shows a 5-second (`1s` in Non E-Ink Mode) per-tab sync/download/series-scan progress banner on Home (`0 Hz` when idle).
- **Native `StaticLayout` Reflow & Pagination**: Tokenizes HTML/EPUB into unified blocks (`MarkupTokenizer`, `HtmlBlockParser`, `HtmlFootnoteExtractor`, `EpubParser`, `EpubCssParser`) and paginates off the main thread using Android's C++ Minikin `StaticLayout` across 13 bundled open-source fonts (`6` Serif, `6` Sans, `1` Mono) plus user-imported `.ttf`/`.otf` folders via `CustomFontStore`, with independent per-tab reading fonts (`Feed`, `Later`, `Books`) and `Regular` (`400`) / `Medium` (`500`) weights.
  - Separates body paragraphs with `0.85em` vertical spacing (with opt-in per-book publisher CSS paragraph spacing that defaults to off, collapses margins, and preserves configured line-spacing rhythm); left-aligned by default with optional inter-word justification and hyphenation when `Justify` is enabled, plus bounded E-Ink-safe EPUB CSS typography (`font-size` scaled off the user's chosen `SIZE`, `text-transform`/`small-caps`, `font-weight`/`font-style`/`text-decoration`, `text-align`, vertical margins, block indents, hanging indents, and `Paragraph indents` first-line indents) controllable per book via `Styles → Configure` (7 toggles) in `Aa` formatting.
  - Renders full-width dithered inline images (plus Frame-0 GIFs with a `GIF` badge, or resized full-color images and color GIF playback when **Non E-Ink Mode** is enabled) with centered captions, bordered 2-token embed cards (YouTube thumbnails, rich 2-token social post quote cards for X/Twitter, Bluesky, Mastodon, Instagram, Threads, Reddit, TikTok, and Substack tweets, static `<lite-youtube>` / `<lite-vimeo>` embed wrappers, Vimeo/Spotify/generic iframes, and `<video>`/`<audio>`, with external tap-to-open and inline card link tapping), EPUB spine chapter breaks, normalized character-offset anchoring across reflows, and reserved final-page footer space for completion or Feed triage actions.
- **Reading Pace & Session Telemetry**: Independent adaptive character-based paces for `Later` (articles) and `Books` (`ReadingPaceTracker`) power `Later` and `Books` time estimates as well as tappable `page x / y` / chapter/book time-left footer counters, while `Feed` consumes `Later`'s article reading pace for time estimates without updating any pace; `ReadingSessionTracker` records active awake screen time (`3m` idle cap, `>10m` session split, `<60s` discard).
- **Carta 1300 E-Ink UI & Settings**: Strict 2-token Day/Night palette (`#FFFFFF` / `#000000`, or opt-in tonal Light `White`/`Light`/`Sepia` and Dark `Black`/`Dark`/`Navy` themes when **Non E-Ink Mode** is enabled) with automatic device dark-theme switching (`Auto` / `Off` / `On`), zero animations/ripples/overscroll (aside from opt-in **Non E-Ink Mode** GIF playback, press feedback, and pull-to-refresh/scroll-hide chrome), Rec. 601 + smoothstep S-curve monochrome `.v2.png` (or resized `.color.png` in Non E-Ink Mode) `RGB_565` artwork (lazy per-page EPUB inline transcoding, non-inverted in Night Mode), adaptive & fallback mipmap launcher icons (White/Black in E-Ink Mode, or 6 schemes — `White`/`Black`/`Blue`/`Navy`/`Red`/`Green` — in Non E-Ink Mode), and one-screen **Settings (`⚙`)** grouped by `1.dp` dividers into Appearance (1-tap **E-Ink Mode** switch, `Dark Mode`, adaptive `Light Theme`/`Dark Theme` with color swatches when E-Ink Mode is Off, `App Icon` with 2-column swatches when E-Ink Mode is Off, `UI Font` full-page picker with `Serif | Sans | Mono`, and `Font Folder` SAF folder importer with `Rescan`/`Change`/`Clear`), Sync/App (`Auto-Download`, optional `Post to Feed` switch when supported), and Accounts (`Accounts` entry opening tab bindings, signed-in account management, and `Connect` flows, plus `Dev Settings`). **Dev Settings** houses `Small Screen Preview (480×800)` dropdown, `Camera Cutout` overlay mode (`Off` / `Render Cutout` / `Debug Bounds`) with multi-source cutout diagnostics, `Storage` breakdown (`Clear Unpinned Cache`), and `Performance` diagnostics.

## Controls & Reading Experience

- **Home (`Feed | Later | Books`)**:
  - **Feed**: Dynamic `4+` row pages (scaled to screen height; adaptive on compact landscape) featuring a metadata eyebrow above the 2-line title (`18.dp` source favicons with `Native API -> Google s2/favicons -> Monogram` fallback, unmasked native-shape badges with adaptive rounded `#FFFFFF` backing on dark transparent icons in Non-E-Ink mode, 1-bit `HeartGlyph` favorite badge, source, reading time, and right-aligned compact relative/`'YY` published date), 2-line snippet, and lighter typography (`Normal` weight / secondary ink) for seen items (`Unseen` oldest-first / `Seen` newest-first). Turning forward past an `Unseen` page (or past the final `Unseen` page) marks those items seen automatically while keeping flipped items stable in-place during the active paging session; in **Non E-Ink Mode**, scrolling past `Unseen` items marks them seen in-place with a bottom `Mark All Seen` button to clear the rest; reaching or swiping/Volume-Down past the end of `Seen` lazily loads older Feed history.
  - **Later**: Dynamic `4+` row article pages (`Later | Archive`) mirroring Feed's layout with a metadata eyebrow above the 2-line title (`18.dp` source favicons with `Native API -> Google s2/favicons -> Monogram` fallback, `HeartGlyph` favorite badge, source, reading time, progress `%`, offline status `Cloud` / `DL…`, and right-aligned compact relative/`'YY` date) plus a 2-line summary snippet; reaching or swiping/Volume-Down past the end of `Archive` lazily loads older Archive pages.
  - **Books**: 3-shelf top-bar selector (`All (N)`, `Active (N)` default for Want to Read + Reading, `Done (N)` for Finished + `[DNF]` books with preserved `%` progress), `[⇅]` sort & view sheet (`Recent Activity`, `Title (A–Z)`, `Author (A–Z)`, `Series (A–Z)`, `Date Added`, `Status`; `Grid | List` view; `Pin Reading First`; `Stack Series`), Calibre EPUB 2/3 `SeriesStack` cards (`N BOOKS` badge, stepped ink borders, drill-down `< Series (N)` view preserving root scroll & page), `2×2` cover grid (or `2`/`3`/`4`-column grid in **Non E-Ink Mode**) and `6`-row compact `List` view with `[⋯]`/long-press **Book Details** sheet (`Want to Read` / `Reading` / `Finished` / `Did Not Finish`, favorite `HeartGlyph`, Open / Download / Remove Download), plus a pinned 1-tap **Continue Reading** bar (`OpenBookGlyph`, book title, status/`%`, chevron) above the bottom tab bar whenever an active book is in progress (tap to resume immediately, long-press for **Book Details**).
  - Pull down to refresh, swipe or press **Volume Up/Down** to flip pages, and tap `[x / y]` to jump to page 1 (or scroll continuously with pull-to-refresh and near-end history loading when **Non E-Ink Mode** is enabled); Feed, Later, TOC, and Settings center cleanly at comfortable reading widths with `36dp` minimum outer gutters on expanded unfolded displays (`>= 600dp` smallest width).
- **Reader Screen**: Absorbs display cutout insets directly into page margins (zero double-padding; symmetric horizontally, per-edge vertically so top camera cutouts don't add extra bottom whitespace above the status strip; in **Non E-Ink Mode** continuous scroll, scrolled text renders edge-to-edge through the top camera hole-punch area while keeping initial scroll-0 titles, paginated/E-Ink pages, and overlay bars clear of cutouts) and hides the status bar while reading across portrait, landscape, and foldable layouts; saves per-configuration typography/margin profiles (`Compact Portrait`, `Compact Landscape`, `Expanded Portrait`, `Expanded Landscape`, with global font family), decoupled `WIDTH` / `HEIGHT` margin steppers, and an optional two-page **Dual-Pane Spread** layout on expanded landscape screens (`>= 600dp` smallest width) with exact `charOffset` re-anchoring across rotations/folds. The bottom status strip is topped by a 4 dp 2-token whole-document progress bar (updating every page for short articles and in sparse `2%` steps for books and `>=50`-page items) and displays 12-hour AM/PM time and battery `%` on the left, a centered chapter title for books, and tappable progress metrics (`page x / y · pct%` or time left for articles when paginated, or `pct%` / time left `· pct%` without page counts when pagination is off; compact `x/y in book/chapter` or time-left counters without `%` for books, skipping page counts when pagination is off) on the right. Tap left/right thirds, swipe, or press **Volume Up/Down** to turn pages/spreads (or scroll continuously by default in **Non E-Ink Mode**, with a 1-tap `Pagination` switch in `Aa` formatting); tap inline footnote markers (rendered as compact raised pills for articles and EPUB 2/3 books, including hidden `<aside>` and non-linear endnotes) to open a bottom-docked footnote box (paged with swipe/buttons/Volume keys in E-Ink mode, scrollable in Non-E-Ink mode) with clickable external links and a **Go to note** jump button for in-flow notes—plus a floating **`← Back to text`** / **`← Back to p. N`** return pill, Back-button return, and inline `↩` backlink jumps that preserve your pre-jump reading progress; tap article titles (on page 1 or in the top overlay bar) to open the original article URL directly in your browser (falling through to page-turn zones on page 1 when no browser handles the link); in **E-Ink Mode**, tap underlined inline hyperlinks (with forgiving touch slop), linked images, or embed cards to open a 2-token **Link** bottom sheet with **Save to Later** (queued offline via `sync_outbox`, or showing a banner notice when no Later source is connected) and **Open in Browser** (showing an inline notice if no browser is installed), while **Non E-Ink Mode** opens them directly in your browser; tap 1-tap final-page buttons pairing a vector glyph with concise text across every location (`HeartGlyph` `Favorite` / `Favorited` toggle alongside `EyeOffGlyph` `Unseen` for `Feed`, `CheckmarkGlyph` `Archive` for `Later`, `ClockGlyph` `Later` for `Archive`, `CheckmarkGlyph` `Finish` for active books, and `RestartGlyph` `Read Again` for finished/DNF books) directly without confirmation; tap center, swipe down (paginated), or scroll up in **Non E-Ink Mode** to smoothly reveal (and scroll down to hide) the status bar, top overlay (back arrow + single-line clickable article title), and bottom overlay (covering the bottom progress/status strip with centered `TocListGlyph`, responsive 1- or 2-column `Aa` live-preview formatting anchored above the bottom bar using an in-place paged `Font (Feed|Later|Books)` picker (`Serif | Sans | Mono` + `[Reg | Med]`, live specimen previews, and user-above-bundled font list) plus inline segmented toggles for `Align`, `Theme`, and `Layout`, 1-tap `HeartGlyph` favorite toggle, optional manual `Fetch Full Article` (`FullTextDownloadGlyph`) when supported, compact 4-status `EInkSelectButton` (`Reading` / `WTR` / `Finished` / `DNF`) for `Books` with automatic `Want to Read → Reading` promotion past page 1, 2-step `CheckmarkGlyph` completion for `Later`/`Archive`, or 1-tap `ClockGlyph` Save to Later and `EyeOffGlyph` Mark Unseen for `Feed` items).

## Module Layout

```text
reader/
├── backends/src/main/kotlin/com/epod/reader/backends/
│   ├── api/                   # AssetDownloader, BackendInterfaces, DefaultBackendRegistry, OkHttpAssetDownloader,
│   │                          # StrictTransportGuardInterceptor
│   ├── auth/                  # AccountStoreContracts, DefaultAccountStore
│   ├── common/                # BoundedResponseReader, ExternalHttpUrl, HashUtils, HtmlEntities, IsoTimestamps,
│   │                          # PlainTextSanitizer, RateLimitExecutor, SharedJson, SyncCycleCache
│   ├── feedbin/               # FeedbinApiClient, FeedbinBackend, FeedbinLinkHeaderParser, FeedbinModels, FeedbinProvider
│   ├── greader/               # GReaderApiClient, GReaderBackend, GReaderIdCodec, GReaderModels, GReaderProvider,
│   │                          # GReaderUrlNormalizer
│   ├── model/                 # BackendDomainModels, NormalizedContentModels
│   └── readwise/              # ReadwiseBackend, ReadwiseMcpClient, ReadwiseModels, ReadwiseProvider,
│                              # ReadwiseReaderApiClient, ReadwiseTags
├── app/src/main/
│   ├── baseline-prof.txt      # ART Baseline Profile for cold-start & pagination hot paths
│   └── kotlin/com/epod/reader/
│       ├── ReaderApplication.kt, AppContainer.kt, MainActivity.kt
│       ├── data/              # AndroidCredentialKeyValueStore, AndroidLegacyReadwiseMigrationSource,
│       │                      # ReaderDatabase (+ sync_outbox), BookLibraryModels, BookLibraryOrganizer,
│       │                      # SyncCoordinator, SyncCacheAndAutoDownloadHelper, SyncMutationDelegate,
│       │                      # CatalogReconciler, SyncOutboxProcessor, ContentDownloadManager,
│       │                      # BookEpubAndSeriesDownloader, ReadingPaceTracker, ReadingSessionTracker,
│       │                      # MonochromeArtworkRepository, FaviconKeyResolver, IcoDecoder,
│       │                      # FaviconImageTranscoder, FaviconCacheRepository, AppPreferences,
│       │                      # FeedSyncJobService
│       ├── engine/            # MarkupTokenizer, HtmlBlockParser, HtmlFootnoteExtractor,
│       │                      # HtmlSocialAndMediaEmbedParser, EmbedClassifier, GifFirstFrameExtractor,
│       │                      # EpubParser, EpubCssParser, EpubRemoteOpfSniffer, PageLayoutEngine,
│       │                      # PageFooterAndSpreadBalancer, AndroidStaticLayoutMeasurer,
│       │                      # ReaderFormatting, DocModels
│       └── ui/                # ReaderViewModel, ReaderUiModels, HomeBooksStateHelper,
│                              # ReaderDocumentOpenHelper, AccountConnectionController,
│                              # ReaderAppearanceCoordinator, FeedSeenController, FavoriteMutationQueue,
│                              # ReaderSessionController, HomePaginationHelper,
│                              # components/ (ReaderIcons, HomeFaviconBadge, EInkFormatters,
│                              #              ReaderPageCanvas, ReaderEmbedCardCanvas),
│                              # screens/ (AccountsScreen, ConnectSourceScreen, HomeScreen,
│                              #           HomeBannersAndBars, HomeLayoutMetrics, HomeArticleRows,
│                              #           HomeBooksGrid, HomeBooksList, BooksSortAndViewSheet,
│                              #           BookDetailsSheet, ReaderScreen, ReaderScreenHelpers,
│                              #           ReaderOverlayAndStatusBars, ReaderFootnoteBox, TocScreen,
│                              #           FormattingSheet, SettingsScreen)
└── scripts/                   # adb-common.sh, adb-deploy.sh, perf-check.sh, publish-release.sh
```
Shared E-Ink UI (`EInkTheme`, `EInkPrimitives`, `EInkIcons`, `KompaktPreviewContainer`, `EInkSettingsScaffold`, `EInkDevSettingsScreen`), security, storage, monochrome luminance, and system utilities are imported from `:core-eink` (`../core-eink`). Also see `:reader-backends` (`backends/`).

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
