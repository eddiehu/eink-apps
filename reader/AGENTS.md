# Reader (`com.epod.reader`) Agent Instructions

## Module Map (`reader/app/src/`)
- Shared dep: `:core-eink` (`EInkTheme`, `EInkPrimitives`, `EInkIcons`, `KompaktPreview`, `EInkSettingsScaffold`, `EInkDevSettingsScreen`, `PerformanceDiagnostics`, `LauncherIconManager`, `SafeKey`, `BoundedMemoryCache`, `MonochromeLuminanceConverter`, `ImageHeaderSniffer`, `EncryptedSharedPreferencesFactory`).
- Root (`main/kotlin/com/epod/reader/`): `ReaderApplication.kt`, `AppContainer.kt`, `MainActivity.kt`.
- `api/`: `AuthStore.kt`, `ReadwiseReaderApiClient.kt`, `ReadwiseMcpClient.kt`, `ReadwiseModels.kt`.
- `data/`: `ReaderDatabase.kt` (v6 `isFavorite`/`tagsJson`, `+ sync_outbox`), `SyncCoordinator.kt`, `CatalogReconciler.kt`, `SyncOutboxProcessor.kt`, `ContentDownloadManager.kt`, `ReadingPaceTracker.kt`, `ReadingSessionTracker.kt`, `MonochromeArtworkRepository.kt`, `AppPreferences.kt`, `NetworkMonitor.kt`, `FeedSyncJobService.kt`.
- `engine/`: `MarkupTokenizer.kt`, `HtmlBlockParser.kt`, `EmbedClassifier.kt`, `GifFirstFrameExtractor.kt`, `EpubParser.kt`, `PageLayoutEngine.kt`, `AndroidStaticLayoutMeasurer.kt`, `ReaderFormatting.kt`, `DocModels.kt`.
- `ui/`: `ReaderViewModel.kt`, `HomePaginationHelper.kt`, `components/` (`ReaderIcons`, `EInkFormatters`), `screens/` (`LoginScreen`, `HomeScreen`, `ReaderScreen`, `TocScreen`, `FormattingSheet`, `SettingsScreen`).
- `res/font/`: Bundled `reader_serif_*` (Noto Serif), `reader_sans_*` (Noto Sans), `reader_mono_*` (Hack).
- `test/kotlin/com/epod/reader/`: `ReadwiseApiAndMcpTest`, `ReadingPaceTrackerTest`, `ReadingSessionAndSyncTest`, `data/FeedSyncSchedulerTest`, `EmbedClassifierTest`, `HtmlAndEpubParserTest`, `PageLayoutEngineTest`, `ReaderViewModelTest`, `testutil/ReaderTestFakes`.

- **Dual-API & Sync (`ReadwiseReaderApiClient`, `ReadwiseMcpClient`, `SyncCoordinator`, `ContentDownloadManager`, `FeedSyncJobService`)**:
  - Send `"Token <token>"` only to Readwise/same-origin hosts; honor `429 Retry-After`; batch `MARK_SEEN`/`MARK_UNSEEN` via `bulkUpdateDocuments`. MCP (`https://mcp2.readwise.io/mcp`, SSE, `protocolVersion = "2025-03-26"`) caches `Mcp-Session-Id` & retries 400/404 once; `books_update_books`/`books_create_sessions` require numeric `Long` `book_id`.
  - Guard Room + `sync_outbox` with `outboxMutex`; deduplicate `UPDATE_PROGRESS`, `MARK_SEEN`/`MARK_UNSEEN`, `SET_FAVORITE` (`"favorites"` tag, fetch-and-merge tags) per `docId`; `ARCHIVE_ARTICLE`/`FINISH_BOOK` supersede `UPDATE_PROGRESS`. Run `hasCompletedTagsBackfill` on v6 upgrade.
  - Bootstrap `feed` (`withHtmlContent = false`, 30d) & `archive` (200); 24h syncs sweep `Later`/`Books` and incrementally sync `Feed`/`Archive` (`updatedAfter`). Lazily page `Archive`/`Feed` (+100); auto-download `Later`, started Books, & covers; fetch `Feed`/`Archive`/`0%` `.epub` on tap (evict unpinned `>7d`/`>25`, refresh 1h S3 URL on 400/403, prune on archive/finish). Schedule 4h Wi-Fi `FeedSyncScheduler` when signed in.

## Pagination & Typography Engine Invariants
- **Parsing & Media (`MarkupTokenizer`, `HtmlBlockParser`, `EmbedClassifier`, `GifFirstFrameExtractor`, `EpubParser`)**: `XmlLite` cap 256, SVG `<image>` unwrap, `>=720w` `srcset`, glyph `<img>` (`1em`, `<=32px`) → alt/`1.2em` image, Frame-0 GIF (`<=16 MB`), `resolveExternalHttpUrl` + `InlineLinkSpan`/`DocBlock.Heading.linkUrl`, unsplittable `EmbedBlock` (`ACTION_VIEW`). Keep animated GIF/WebP alongside `.v2.png`/`.color.png`; `backfillMissingInlineImages` runs off-lock (24h `.fail`/`.animfail`). `nonEInkMode` (`false` default) uses `.color.png`, color GIFs (`AnimatedImageDrawable`, `0 Hz` screen-off, non-inverted), scrollable `HomeScreen` (`EInkScrollableList`/`EInkScrollableGrid`), & per-tab (`Feed`/`Later`/`Books`) Reader `Pagination` toggle (`Off` default in `FormattingSheet`); Feed mark-seen-on-flip on in E-Ink mode.
- **Layout (`PageLayoutEngine` + `AndroidStaticLayoutMeasurer`)**:
  - Off-main-thread (`Dispatchers.Default`), bundled fonts (`fontFeatureSettings = "kern, liga"`, `HINTING_OFF`), ink `UnderlineSpan` for `RichText.links`, `TextSlice.links`/`blockLinkUrl` + `findLinkUrlAt` tap hit-testing in `ReaderScreen`.
  - `0.9em` body first-line indent; `justified = false` default (`JUSTIFICATION_MODE_INTER_WORD` + `HYPHENATION_FREQUENCY_NORMAL` when toggled).
  - Reserve `56.dp` on final page (`rebalanceFinalPageForFooter`) for completion actions; anchor position by normalized char offset (`0f..0.999f` before last page, `1f` on last).

## Telemetry, Cutouts & Input Invariants
- **Pace (`ReadingPaceTracker`)**: EWMA (`alpha = 0.20f`, clamped `400f..4000f` CPM) over forward turns (`2.5s..180s` dwell, `>= 120` chars).
- **Sessions (`ReadingSessionTracker`)**: Checkpoint active book session JSON to `AppPreferences`; awake interactive time only (`3m` idle cap, `>10m` split on lock/bg, `<60s` discard).
- **Display & Keys (`MainActivity`)**: `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS`; hide status bar while reading and reveal with `readerOverlayTopInset` (zeroed inside `KompaktPreview`). Intercept `KEYCODE_VOLUME_UP`/`DOWN` (`repeatCount == 0`) when `isPaginatedScreen` (`Home` when `!nonEInkMode`, `Reader` when `isEffectiveReaderPaginated`, `Toc`).
- **Home Progress Cadence**: `HomeScreen` samples `syncProgress` via `eInkPollIntervalMs` (`5s` E-Ink, `1s` Non-E-Ink) when `syncProgress.active` and `Lifecycle.State.RESUMED` (`0 Hz` idle/screen-off).
- **Known Gap**: `androidx.profileinstaller` wired in `app/build.gradle.kts`, but `app/src/main/baseline-prof.txt` is not yet authored.
