# Reader (`com.epod.reader`) Agent Instructions

## Module Map (`reader/app/src/`)
- Shared dep: `:core-eink` (`EInkTheme`, `EInkPrimitives`, `EInkIcons`, `KompaktPreview`, `EInkSettingsScaffold`, `EInkDevSettingsScreen`, `PerformanceDiagnostics`, `LauncherIconManager`, `SafeKey`, `BoundedMemoryCache`, `MonochromeLuminanceConverter`, `ImageHeaderSniffer`, `EncryptedSharedPreferencesFactory`).
- Root (`main/kotlin/com/epod/reader/`): `ReaderApplication.kt`, `AppContainer.kt`, `MainActivity.kt`.
- `api/`: `AuthStore.kt`, `ReadwiseReaderApiClient.kt`, `ReadwiseMcpClient.kt`, `ReadwiseModels.kt`.
- `data/`: `ReaderDatabase.kt` (v6 `isFavorite`/`tagsJson`, `+ sync_outbox`), `SyncCoordinator.kt`, `CatalogReconciler.kt`, `SyncOutboxProcessor.kt`, `ContentDownloadManager.kt`, `ReadingPaceTracker.kt`, `ReadingSessionTracker.kt`, `MonochromeArtworkRepository.kt`, `AppPreferences.kt`, `NetworkMonitor.kt`, `FeedSyncJobService.kt`.
- `engine/`: `MarkupTokenizer.kt`, `HtmlBlockParser.kt`, `EmbedClassifier.kt`, `GifFirstFrameExtractor.kt`, `EpubParser.kt`, `PageLayoutEngine.kt`, `AndroidStaticLayoutMeasurer.kt`, `ReaderFormatting.kt`, `DocModels.kt`.
- `ui/`: `ReaderViewModel.kt`, `HomePaginationHelper.kt`, `components/` (`ReaderIcons`, `EInkFormatters`, `ReaderPageCanvas`), `screens/` (`LoginScreen`, `HomeScreen`, `ReaderScreen`, `TocScreen`, `FormattingSheet`, `SettingsScreen`).
- `res/font/`: Bundled `reader_serif_*` (Noto Serif), `reader_sans_*` (Noto Sans), `reader_mono_*` (Hack).
- `test/kotlin/com/epod/reader/`: `ReadwiseApiAndMcpTest`, `ReadingPaceTrackerTest`, `ReadingSessionAndSyncTest`, `data/AppPreferencesFormattingTest`, `data/FeedSyncSchedulerTest`, `EmbedClassifierTest`, `HtmlAndEpubParserTest`, `PageLayoutEngineTest`, `ReaderViewModelTest`, `ResponsiveLayoutHelperTest`, `testutil/ReaderTestFakes`.

- **Sync (`ReadwiseReaderApiClient`, `ReadwiseMcpClient`, `SyncCoordinator`, `ContentDownloadManager`, `FeedSyncJobService`)**:
  - `"Token <token>"` only to Readwise/same-origin; honor `429 Retry-After`; batch `MARK_SEEN`/`UNSEEN` via `bulkUpdateDocuments`. MCP (`mcp2.readwise.io/mcp`, SSE, `2025-03-26`) caches `Mcp-Session-Id`, retries 400/404 once; `books_update_books`/`books_create_sessions` take `Long` `book_id`.
  - Guard Room + `sync_outbox` with `outboxMutex`; dedupe `UPDATE_PROGRESS`/`MARK_*`/`SET_FAVORITE` (`"favorites"` tag merge); `ARCHIVE_ARTICLE`/`FINISH_BOOK` supersede `UPDATE_PROGRESS`; `hasCompletedTagsBackfill` on v6.
  - Bootstrap `feed` (30d, no HTML) & `archive` (200); 24h syncs sweep `Later`/`Books`, incremental `Feed`/`Archive` (`updatedAfter`). Lazy page `Archive`/`Feed` (+100); auto-DL `Later`, started Books, covers; tap-fetch `Feed`/`Archive`/`0%` `.epub` (evict `>7d`/`>25`, refresh S3 on 400/403, prune on archive/finish). 4h Wi-Fi `FeedSyncScheduler`.

## Pagination & Typography Engine Invariants
- **Parsing/Media (`MarkupTokenizer`, `HtmlBlockParser`, `EmbedClassifier`, `GifFirstFrameExtractor`, `EpubParser`)**: `XmlLite` cap 256, SVG `<image>` unwrap, `>=720w` `srcset`, glyph `<img>` (`1em`, `<=32px`) → alt/`1.2em` image, Frame-0 GIF (`<=16 MB`), `resolveExternalHttpUrl` + `InlineLinkSpan`/`Heading.linkUrl`, unsplittable `EmbedBlock`. Keep animated GIF/WebP alongside `.v2.png`/`.color.png`; `backfillMissingInlineImages` runs off-lock (24h `.fail`/`.animfail`). `nonEInkMode` uses `.color.png`, color GIFs (`AnimatedImageDrawable`, `0 Hz` screen-off), scrollable `HomeScreen` (`EInkScrollableList`/`Grid`), & per-tab `Pagination` toggle (`Off` default).
- **Layout (`PageLayoutEngine`, `AndroidStaticLayoutMeasurer`)**:
  - Off-main (`Dispatchers.Default`), bundled fonts (`"kern, liga"`, `HINTING_OFF`), ink `UnderlineSpan`, `TextSlice.links`/`blockLinkUrl` + `findLinkUrlAt` hit-testing (local pane coords via `PageLayoutMetrics`).
  - `0.85em` paragraph gap; `justified=false` default (`INTER_WORD` + `HYPHENATION_FREQUENCY_NORMAL`); decoupled `horizontalMarginDp` (`8..140dp`) / `verticalMarginDp` (`8..72dp`), wide media caps, global `fontFamily`, per-`DisplayConfigBucket` (`COMPACT_*`/`EXPANDED_*`) profiles.
  - Reserve `56.dp` on final page (`rebalanceFinalPageForFooter`); anchor via `charOffset` / normalized progress (`0..0.999f` before last page, `1f` on last).

## Telemetry, Cutouts & Input Invariants
- **Pace/Sessions (`ReadingPaceTracker`, `ReadingSessionTracker`)**: EWMA (`alpha=0.20f`, `400..4000f` CPM, `2.5..180s` dwell, `>=120` chars, spread chars in dual-pane). Sessions checkpoint JSON to `AppPreferences` for awake time (`3m` idle cap, `>10m` split, `<60s` discard).
- **Display & Keys (`MainActivity`)**: `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS`, unlocked orientation (`configChanges`), config-keyed status bar inset cache. Reader skips `.displayCutoutPadding()` so `PageLayoutEngine` absorbs symmetric `DisplayCutoutInsets` (zeroed in `KompaktPreview`); hide status bar while reading, reveal via `readerOverlayTopInset` + horizontal cutout padding on overlays/strip. Intercept Vol Up/Down (`repeatCount==0`) when `isPaginatedScreen`.
- **Responsive UI (`HomeScreen`, `TocScreen`, `FormattingSheet`, `EInkSettingsScaffold`)**: Wide screens cap Feed/Later/TOC/paginated-Books (`680dp`) & Settings (`600dp`), scale scrollable Books (`2`/`3`/`4` cols), adapt Feed (`4+`) & compact-landscape rows, and switch `FormattingSheet` to 2-col (`>=600dp`) with `H-MARGIN`/`V-MARGIN` & `LAYOUT` (`Single`/`Dual` in `EXPANDED_LANDSCAPE`). In `nonEInkMode` Feed `Unseen`, `HomeScreen` marks scrolled-past rows (`feedUnseenScrolledPastIdsToMark` + `markFeedArticlesSeenOnScroll`, in-place via `sessionSeenIds` + 1.5s debounce) & shows `Mark All Seen` footer (`markAllFeedUnseenSeen` optimistic clear).
- **Home Progress Cadence**: `HomeScreen` samples `syncProgress` via `eInkPollIntervalMs` (`5s` E-Ink, `1s` Non-E-Ink) when `active` & `RESUMED` (`0 Hz` idle/screen-off).
- **Known Gap**: `androidx.profileinstaller` wired in `build.gradle.kts`; `app/src/main/baseline-prof.txt` not yet authored.
