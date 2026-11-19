# Reader (`com.epod.reader`) Agent Instructions

## Module Map (`reader/app/src/`)
- Shared dep: `:core-eink` (`EInkTheme`, `EInkPrimitives`, `EInkIcons`, `KompaktPreview`, `EInkSettingsScaffold`, `EInkDevSettingsScreen`, `PerformanceDiagnostics`, `LauncherIconManager`, `SafeKey`, `BoundedMemoryCache`, `MonochromeLuminanceConverter`, `ImageHeaderSniffer`, `EncryptedSharedPreferencesFactory`).
- Root (`main/kotlin/com/epod/reader/`): `ReaderApplication.kt`, `AppContainer.kt`, `MainActivity.kt`.
- `api/`: `AuthStore.kt`, `ReadwiseReaderApiClient.kt`, `ReadwiseMcpClient.kt`, `ReadwiseModels.kt`.
- `data/`: `ReaderDatabase.kt` (`+ sync_outbox`), `SyncCoordinator.kt`, `CatalogReconciler.kt`, `SyncOutboxProcessor.kt`, `ContentDownloadManager.kt`, `ReadingPaceTracker.kt`, `ReadingSessionTracker.kt`, `MonochromeArtworkRepository.kt`, `AppPreferences.kt`, `NetworkMonitor.kt`, `FeedSyncJobService.kt`.
- `engine/`: `MarkupTokenizer.kt`, `HtmlBlockParser.kt`, `EmbedClassifier.kt`, `GifFirstFrameExtractor.kt`, `EpubParser.kt`, `PageLayoutEngine.kt`, `AndroidStaticLayoutMeasurer.kt`, `ReaderFormatting.kt`, `DocModels.kt`.
- `ui/`: `ReaderViewModel.kt`, `HomePaginationHelper.kt`, `components/` (`ReaderIcons`, `EInkFormatters`), `screens/` (`LoginScreen`, `HomeScreen`, `ReaderScreen`, `TocScreen`, `FormattingSheet`, `SettingsScreen`).
- `res/font/`: Bundled `reader_serif_*` (Noto Serif), `reader_sans_*` (Noto Sans), `reader_mono_*` (Hack).
- `test/kotlin/com/epod/reader/`: `ReadwiseApiAndMcpTest`, `ReadingPaceTrackerTest`, `ReadingSessionAndSyncTest`, `data/FeedSyncSchedulerTest`, `EmbedClassifierTest`, `HtmlAndEpubParserTest`, `PageLayoutEngineTest`, `ReaderViewModelTest`, `testutil/ReaderTestFakes`.

## Readwise Dual-API & Sync Invariants
- **REST v3 (`ReadwiseReaderApiClient`)**: Send `"Token <token>"` **only** to Readwise/same-origin hosts—never leak auth headers to S3 pre-signed URLs or third-party image CDNs. Honor HTTP `429 Retry-After` backoff. Use `bulkUpdateDocuments` (`PATCH /api/v3/bulk_update/`) for batched `MARK_SEEN`/`MARK_UNSEEN` outbox writes.
- **Books MCP (`ReadwiseMcpClient` → `https://mcp2.readwise.io/mcp`)**: Streamable HTTP JSON-RPC 2.0 + SSE (`protocolVersion = "2025-03-26"`). Cache `Mcp-Session-Id` and auto-reinitialize once on HTTP 400/404. Tools `books_update_books` and `books_create_sessions` require **numeric `Long` `book_id`**.
- **Outbox & Offline Policy (`SyncCoordinator` + `ContentDownloadManager` + `FeedSyncJobService`)**:
  - Guard all Room + `sync_outbox` mutations with `outboxMutex`. Deduplicate `UPDATE_PROGRESS` and `MARK_SEEN`/`MARK_UNSEEN` per `docId`; `ARCHIVE_ARTICLE` and `FINISH_BOOK` supersede prior pending `UPDATE_PROGRESS` rows.
  - Sync `feed` metadata (`withHtmlContent = false`, **30-day** initial window); keep incremental sync metadata-only. Seed `archive` with 2 pages (200 items); lazily paginate older `Archive` & `Feed` via persisted cursors (+100 items on boundary prefetch or swipe/Vol-Down past end, preserved across 24h full syncs). Auto-download `Later`, started Books (`readingProgress > 0`/`currently_reading`), and active Book covers; fetch `Feed`, `Archive` bodies, and `0%` `.epub`s on tap (unpinned cache evicts `>7d`/`>25` docs).
  - Schedule 4-hour Wi-Fi + battery-not-low `JobScheduler` background sync (`FeedSyncJobService`) via `FeedSyncScheduler` when signed in. Refresh expired 1-hour S3 `raw_source_url` once on HTTP 400/403 during EPUB download; prune local files on archive/finish.

## Pagination & Typography Engine Invariants
- **Parsing & Media (`MarkupTokenizer`, `HtmlBlockParser`, `EmbedClassifier`, `GifFirstFrameExtractor`, `EpubParser`)**: `XmlLite` depth cap 256, SVG `<image>` unwrapping, `>=720w` `srcset`, Frame-0 GIF slicing (`<=16 MB`), and unsplittable `EmbedBlock` cards (`http(s)` only, YouTube thumbnails, browser-aware `ACTION_VIEW` tap). Keep animated EPUB GIF/WebP siblings alongside `.v2.png`/`.color.png`; `loadParsedDocument` returns immediately while `backfillMissingInlineImages` runs off-lock with 24h `.fail`/`.animfail` markers. `nonEInkMode` (`false` default) switches art to resized `.color.png` (offline sibling fallback) and enables full-color GIFs (`AnimatedImageDrawable`, `0 Hz` screen-off gating, never inverted); Feed mark-seen-on-flip is always active.
- **Layout (`PageLayoutEngine` + `AndroidStaticLayoutMeasurer`)**:
  - Run off-main-thread on `Dispatchers.Default`; use bundled fonts with `fontFeatureSettings = "kern, liga"` and `HINTING_OFF`.
  - Apply `0.9em` first-line indent on body paragraphs; keep `justified = false` by default (enable `JUSTIFICATION_MODE_INTER_WORD` + `HYPHENATION_FREQUENCY_NORMAL` only when `FormattingState.justified` is toggled on).
  - Reserve `56.dp` on the final page (`rebalanceFinalPageForFooter`) for inline completion actions.
  - Anchor reading position by normalized char offset (`0f..0.999f` before last page, `1f` on last page) so formatting reflows preserve place.

## Telemetry, Cutouts & Input Invariants
- **Pace (`ReadingPaceTracker`)**: EWMA (`alpha = 0.20f`, clamped `400f..4000f` CPM) over forward page turns (`2.5s..180s` dwell, `>= 120` chars).
- **Sessions (`ReadingSessionTracker`)**: Checkpoint active book session JSON to `AppPreferences`; count awake interactive time only (`3m` idle cap, `>10m` split on lock/background, `<60s` discard).
- **Display & Keys (`MainActivity`)**: Use `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS`; keep status bar hidden while reading and reveal it with `readerOverlayTopInset` (zeroed inside `KompaktPreview`). Intercept `KEYCODE_VOLUME_UP`/`DOWN` (`repeatCount == 0`) when `isPaginatedScreen` (`Home`, `Reader`, `Toc`).
- **Home Progress Cadence**: `HomeScreen` samples `syncProgress` every 5s while `syncProgress.active` and `Lifecycle.State.RESUMED` (`0 Hz` idle or screen-off/backgrounded).
- **Known Gap**: `androidx.profileinstaller` is wired in `app/build.gradle.kts`, but `app/src/main/baseline-prof.txt` is not yet authored.
