# Reader (`com.epod.reader`) Agent Instructions

## Module Map (`reader/app/src/`)
- Shared dep: `:core-eink` (`EInkTheme`, `EInkPrimitives`, `EInkScrollable`, `EInkSettingsScaffold`, `KompaktPreview`, `SafeKey`, `MonochromeLuminanceConverter`, `MonochromeArtworkCache`, `NetworkMonitor`, `ColdStartTracker`, `EncryptedSharedPreferencesFactory`; see `core-eink/AGENTS.md`).
- Root (`main/kotlin/com/epod/reader/`): `ReaderApplication.kt`, `AppContainer.kt`, `MainActivity.kt`.
- `api/`: `AuthStore.kt`, `ReadwiseReaderApiClient.kt`, `ReadwiseMcpClient.kt`, `ReadwiseModels.kt`.
- `data/`: `ReaderDatabase.kt` (v6 `isFavorite`/`tagsJson`, `+ sync_outbox`), `SyncCoordinator.kt`, `CatalogReconciler.kt`, `SyncOutboxProcessor.kt`, `ContentDownloadManager.kt`, `ReadingPaceTracker.kt`, `ReadingSessionTracker.kt`, `MonochromeArtworkRepository.kt`, `AppPreferences.kt`, `FeedSyncJobService.kt`.
- `engine/`: `MarkupTokenizer.kt`, `HtmlBlockParser.kt`, `EmbedClassifier.kt`, `GifFirstFrameExtractor.kt`, `EpubParser.kt`, `PageLayoutEngine.kt`, `AndroidStaticLayoutMeasurer.kt`, `ReaderFormatting.kt`, `DocModels.kt`.
- `ui/`: `ReaderViewModel.kt`, `FeedSeenController.kt`, `FavoriteMutationQueue.kt`, `ReaderSessionController.kt`, `HomePaginationHelper.kt`, `components/` (`ReaderIcons`, `EInkFormatters`, `ReaderPageCanvas`), `screens/` (`LoginScreen`, `HomeScreen`, `ReaderScreen`, `TocScreen`, `FormattingSheet`, `SettingsScreen`).
- `res/font/`: Bundled `reader_serif_*` (Noto Serif), `reader_sans_*` (Noto Sans), `reader_mono_*` (Hack).
- `test/kotlin/com/epod/reader/`: `ReadwiseApiAndMcpTest`, `ReadingPaceTrackerTest`, `ReadingSessionAndSyncTest`, `data/AppPreferencesFormattingTest`, `data/FeedSyncSchedulerTest`, `EmbedClassifierTest`, `HtmlAndEpubParserTest`, `PageLayoutEngineTest`, `ReaderViewModelTest`, `ResponsiveLayoutHelperTest`, `testutil/ReaderTestFakes`.

- **Sync & Auth Isolation (`ReadwiseReaderApiClient`, `ReadwiseMcpClient`, `SyncCoordinator`, `ContentDownloadManager`, `FeedSyncJobService`)**:
  - `"Token <token>"` only to Readwise/same-origin; honor `429 Retry-After`; batch `MARK_SEEN`/`UNSEEN` via `bulkUpdateDocuments`. MCP (`mcp2.readwise.io/mcp`, SSE, `2025-03-26`) caches `Mcp-Session-Id`, clears on sign-out, retries 400/404 once; `books_update_books`/`books_create_sessions` take `Long` `book_id`.
  - Track `sessionOwnerTokenHash` (`SHA-256`) in `AppPreferences`; serialize `completeSignIn` & `signOutAndClearLocalData` under `syncMutex` → `flushMutex` → `outboxMutex` and wipe Room/outbox/files/sessions on logout or owner mismatch.
  - Guard Room + `sync_outbox` with `outboxMutex`; batch `markArticlesSeen` & `clearUnpinnedCache` in Room transactions; dedupe `UPDATE_PROGRESS`/`MARK_*`/`SET_FAVORITE` (`"favorites"` tag merge); `ARCHIVE_ARTICLE`/`FINISH_BOOK` supersede `UPDATE_PROGRESS`.
  - Bootstrap `feed` (30d, no HTML) & `archive` (200); 24h syncs sweep `Later`/`Books`, incremental `Feed`/`Archive` (`updatedAfter`). Lazy page `Archive`/`Feed` (+100); auto-DL `Later`, started Books, covers; tap-fetch `Feed`/`Archive`/`0%` `.epub` (evict `>7d`/`>25`, refresh S3 on 400/403, prune on archive/finish). 4h Wi-Fi `FeedSyncScheduler`.

## Pagination & Typography Engine Invariants
- **Parsing/Media (`MarkupTokenizer`, `HtmlBlockParser`, `EmbedClassifier`, `GifFirstFrameExtractor`, `EpubParser`)**: `XmlLite` cap 256, raw-text close-tag boundary checks, HTML5 `<a>` auto-close + span/inline-stack caps (`4,096`/`32`), `ZipEntryIndex` (`<=25k` entries, `<=1,024`-char names), SVG `<image>` unwrap, `>=720w` `srcset`, glyph `<img>` → alt/`1.2em` image, Frame-0 GIF (`<=16 MB`), aspect-scaled `AnimatedImageDrawable` (`0 Hz` screen-off), unsplittable `EmbedBlock`.
- **Layout (`PageLayoutEngine`, `AndroidStaticLayoutMeasurer`)**:
  - Off-main (`Dispatchers.Default`), pre-evicting `2`-layout / `600k`-char LRU, bundled fonts (`"kern, liga"`, `HINTING_OFF`), ink `UnderlineSpan`, `TextSlice.links`/`blockLinkUrl` + `findLinkUrlAt` hit-testing.
  - `0.85em` paragraph gap; `justified=false` default; decoupled `horizontalMarginDp` (`8..140dp`) / `verticalMarginDp` (`8..72dp`), global `fontFamily`, per-`DisplayConfigBucket` profiles; reserve `56.dp` on final page.

## Telemetry, Cutouts & Input Invariants
- **Pace, Sessions & Checkpoints (`ReadingPaceTracker`, `ReadingSessionTracker`, `ReaderSessionController`)**: EWMA (`alpha=0.20f`, `400..4000f` CPM, `2.5..180s` dwell, `>=120` chars). Checkpoint sessions JSON (`3m` idle cap, `>10m` split, `<60s` discard). Page turns update `anchoredProgress` immediately, throttle SQLite checkpoints to `15s`, and defer Home shelf updates until returning to `Home`.
- **Cold Start, Display & Keys (`AppContainer`, `MainActivity`)**: Render themed Frame 1 `Box` until `isCoreReadyFlow` completes background warm (`authStore`, `database`, `appPreferences`), then mount `ReaderViewModel` + `reportFullyDrawn()`. Hide status bar reading (`readerOverlayTopInset` + cutout padding on overlays/strip); intercept Vol Up/Down if `isPaginatedScreen`; dual-pane `Toc` uses `resolveActiveReaderCharOffset`.
- **Responsive UI (`HomeScreen`, `FeedSeenController`, `TocScreen`, `FormattingSheet`, `EInkSettingsScaffold`)**: Cap Feed/Later/TOC/Books (`680dp`) & Settings (`600dp`), scale Books (`2/3/4` cols), adapt Feed rows; `ReaderBottomStatusStrip` shows `h:mm · battery%`, chapter, & book counters. `FeedSeenController` guards `sessionSeenIds`, `suppressedFeedUnseenIds` (`prevSessionSeen + idsToMark`), & serialized `pendingFeedSeenWriteJob`. `HomeScreen` polls `syncProgress` (`5s`/`1s`, `0 Hz` off).
