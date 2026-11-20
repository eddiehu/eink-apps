# Reader (`com.epod.reader`) Agent Instructions

## Module Map (`reader/app/src/`)
- Shared dep: `:core-eink` (`EInkTheme`, `EInkPrimitives`, `EInkIcons`, `KompaktPreview`, `EInkSettingsScaffold`, `EInkDevSettingsScreen`, `PerformanceDiagnostics`, `LauncherIconManager`, `SafeKey`, `BoundedMemoryCache`, `MonochromeLuminanceConverter`, `ImageHeaderSniffer`, `EncryptedSharedPreferencesFactory`).
- Root (`main/kotlin/com/epod/reader/`): `ReaderApplication.kt`, `AppContainer.kt`, `MainActivity.kt`.
- `api/`: `AuthStore.kt`, `ReadwiseReaderApiClient.kt`, `ReadwiseMcpClient.kt`, `ReadwiseModels.kt`.
- `data/`: `ReaderDatabase.kt` (v5 `sourceUrl`, `+ sync_outbox`), `SyncCoordinator.kt`, `CatalogReconciler.kt`, `SyncOutboxProcessor.kt`, `ContentDownloadManager.kt`, `ReadingPaceTracker.kt`, `ReadingSessionTracker.kt`, `MonochromeArtworkRepository.kt`, `AppPreferences.kt`, `NetworkMonitor.kt`, `FeedSyncJobService.kt`.
- `engine/`: `MarkupTokenizer.kt`, `HtmlBlockParser.kt`, `EmbedClassifier.kt`, `GifFirstFrameExtractor.kt`, `EpubParser.kt`, `PageLayoutEngine.kt`, `AndroidStaticLayoutMeasurer.kt`, `ReaderFormatting.kt`, `DocModels.kt`.
- `ui/`: `ReaderViewModel.kt`, `HomePaginationHelper.kt`, `components/` (`ReaderIcons`, `EInkFormatters`), `screens/` (`LoginScreen`, `HomeScreen`, `ReaderScreen`, `TocScreen`, `FormattingSheet`, `SettingsScreen`).
- `res/font/`: Bundled `reader_serif_*` (Noto Serif), `reader_sans_*` (Noto Sans), `reader_mono_*` (Hack).
- `test/kotlin/com/epod/reader/`: `ReadwiseApiAndMcpTest`, `ReadingPaceTrackerTest`, `ReadingSessionAndSyncTest`, `data/FeedSyncSchedulerTest`, `EmbedClassifierTest`, `HtmlAndEpubParserTest`, `PageLayoutEngineTest`, `ReaderViewModelTest`, `testutil/ReaderTestFakes`.

## Readwise Dual-API & Sync Invariants
- **REST v3 (`ReadwiseReaderApiClient`)**: Send `"Token <token>"` **only** to Readwise/same-origin hosts—never to S3 pre-signed URLs or image CDNs. Honor HTTP `429 Retry-After` backoff. Use `bulkUpdateDocuments` (`PATCH /api/v3/bulk_update/`) for batched `MARK_SEEN`/`MARK_UNSEEN` outbox writes.
- **Books MCP (`ReadwiseMcpClient` → `https://mcp2.readwise.io/mcp`)**: Streamable HTTP JSON-RPC 2.0 + SSE (`protocolVersion = "2025-03-26"`). Cache `Mcp-Session-Id` and auto-reinitialize once on HTTP 400/404. `books_update_books` and `books_create_sessions` require **numeric `Long` `book_id`**.
- **Outbox & Offline Policy (`SyncCoordinator` + `ContentDownloadManager` + `FeedSyncJobService`)**:
  - Guard Room + `sync_outbox` mutations with `outboxMutex`. Deduplicate `UPDATE_PROGRESS` and `MARK_SEEN`/`MARK_UNSEEN` per `docId`; `ARCHIVE_ARTICLE`/`FINISH_BOOK` supersede prior pending `UPDATE_PROGRESS`.
  - Sync `feed` metadata (`withHtmlContent = false`, 30d window) & seed `archive` (200 items) on bootstrap/`forceFullSync`; routine 24h syncs full-sweep `Later`/`Books` and keep `Feed`/`Archive` incremental (`updatedAfter`). Lazily page older `Archive`/`Feed` via cursors (+100 items, kept across 24h syncs). Auto-download `Later`, started Books (`>0`/`currently_reading`), & Book covers; fetch `Feed`, `Archive` bodies, & `0%` `.epub`s on tap (evict unpinned `>7d`/`>25`).
  - Schedule 4h Wi-Fi + battery-not-low `JobScheduler` sync (`FeedSyncJobService`) via `FeedSyncScheduler` when signed in. Refresh 1h S3 `raw_source_url` once on HTTP 400/403 during EPUB download; prune local files on archive/finish.

## Pagination & Typography Engine Invariants
- **Parsing & Media (`MarkupTokenizer`, `HtmlBlockParser`, `EmbedClassifier`, `GifFirstFrameExtractor`, `EpubParser`)**: `XmlLite` depth cap 256, SVG `<image>` unwrapping, `>=720w` `srcset`, glyph `<img>` (emoji class/CDN, `1em`, `<=32px`) → alt or `1.2em` image, Frame-0 GIF slicing (`<=16 MB`), `resolveExternalHttpUrl` (`http(s)` only, relative to `sourceUrl`) + `InlineLinkSpan`/`DocBlock.Heading.linkUrl`, and unsplittable `EmbedBlock` cards (`http(s)` only, YouTube thumbs, browser-aware `ACTION_VIEW`). Keep animated EPUB GIF/WebP siblings alongside `.v2.png`/`.color.png`; `loadParsedDocument` returns immediately while `backfillMissingInlineImages` runs off-lock with 24h `.fail`/`.animfail` markers. `nonEInkMode` (`false` default) uses `.color.png` (offline sibling fallback) and full-color GIFs (`AnimatedImageDrawable`, `0 Hz` screen-off gating, never inverted); Feed mark-seen-on-flip is always on.
- **Layout (`PageLayoutEngine` + `AndroidStaticLayoutMeasurer`)**:
  - Run off-main-thread on `Dispatchers.Default`; bundled fonts (`fontFeatureSettings = "kern, liga"`, `HINTING_OFF`), ink `UnderlineSpan` for `RichText.links`, and `TextSlice.links`/`blockLinkUrl` + `findLinkUrlAt` tap hit-testing in `ReaderScreen`.
  - `0.9em` body first-line indent; `justified = false` default (`JUSTIFICATION_MODE_INTER_WORD` + `HYPHENATION_FREQUENCY_NORMAL` when toggled).
  - Reserve `56.dp` on final page (`rebalanceFinalPageForFooter`) for completion actions; anchor position by normalized char offset (`0f..0.999f` before last page, `1f` on last).

## Telemetry, Cutouts & Input Invariants
- **Pace (`ReadingPaceTracker`)**: EWMA (`alpha = 0.20f`, clamped `400f..4000f` CPM) over forward page turns (`2.5s..180s` dwell, `>= 120` chars).
- **Sessions (`ReadingSessionTracker`)**: Checkpoint active book session JSON to `AppPreferences`; count awake interactive time only (`3m` idle cap, `>10m` split on lock/background, `<60s` discard).
- **Display & Keys (`MainActivity`)**: Use `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS`; keep status bar hidden while reading and reveal it with `readerOverlayTopInset` (zeroed inside `KompaktPreview`). Intercept `KEYCODE_VOLUME_UP`/`DOWN` (`repeatCount == 0`) when `isPaginatedScreen` (`Home`, `Reader`, `Toc`).
- **Home Progress Cadence**: `HomeScreen` samples `syncProgress` every 5s while `syncProgress.active` and `Lifecycle.State.RESUMED` (`0 Hz` idle or screen-off/backgrounded).
- **Known Gap**: `androidx.profileinstaller` is wired in `app/build.gradle.kts`, but `app/src/main/baseline-prof.txt` is not yet authored.
