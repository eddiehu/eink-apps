# Reader (`com.epod.reader`)

Multi-backend RSS, Read-Later & EPUB e-reader depending on `:core-eink` (`core-eink/AGENTS.md`), `:core-common` (`core-common/AGENTS.md`), and `:reader-backends` (`reader/backends/AGENTS.md`).

## Map (`reader/app/src/main/kotlin/com/epod/reader/`)
- Root: `ReaderApplication`, `AppContainer` (DI + async prewarm), `MainActivity`, `baseline-prof.txt`.
- `data/db/` (`data.db`): Room v14 schema, DAOs, Feed directory & Book library organizers (`ReaderDatabase`, `ReaderDaos`).
- `data/prefs/`: Sub-interfaces (`ReaderFormattingPreferences`, `FeedNavigationPreferences`, `BookLibraryPreferences`, `XRayPreferences`) behind `AppPreferences`, credentials, legacy Readwise migration, pace/session trackers (`data.prefs`).
- `data/sync/`: Multi-tab sync, integrity/cleanup helper, article & book/account mutation delegates, outbox flush, catalog reconciler, feed management, JobServices (`SyncCoordinator`, `SyncMutationDelegate`, `SyncOutboxProcessor`, `FeedManagementDelegate`).
- `data/content/`: HTML/EPUB downloaders, `ArticleHtmlPersistenceHelper`, inline/prefetch/animated/viewer caches (`ContentDownloadManager`, `ArticleInlineImageDownloader`, `RssFeedImagePrefetcher`, `AnimatedMediaCache`, `ViewerHighResImageCache`), monochrome artwork repo.
- `data/favicon/`: Favicon resolution, ICO decoder, transcoder, disk store & cache (`FaviconCacheRepository`, `FaviconDiskStore`).
- `data/xray/`: Gemini X-Ray client + prompt/schema & parser helpers, encrypted key store, retry executor, rolling book indexer & JobService (`GeminiXRayLlmClient`, `XRayBookIndexer`, `XRayIndexRepository`).
- `engine/model/`: Document blocks, page layout models, formatting config (`DocModels`, `PageLayoutModels`, `ReaderFormatting`).
- `engine/html/`: Tokenizer, HTML block parser (`HtmlBlockParseSession` + media/social, table-bridge, inline-text helpers), CSS cascade, footnotes, social embeds, GIF frame extractor.
- `engine/epub/`: Streaming ZIP/OPF/TOC/CSS/SVG EPUB parser (`EpubParser`, `EpubOpfAndTocParser`, `EpubStylesheetAndSvgHelper`, `EpubXmlLite`) & remote OPF sniffer.
- `engine/table/`: HTML table parser (`HtmlTableParser`, `HtmlTableCellAndMatrixHelper`) + grid/stacked inline & viewer engines (`TableLayoutEngine`, `TableGridLayoutEngine`, `TableStackedCardLayoutEngine`).
- `engine/layout/`: `StaticLayout` measurer (`AndroidStaticLayoutMeasurer`, `StaticLayoutSpannableBuilder`), pagination (`PageLayoutEngine`, `PageImageLayoutHelper`, `PageEmbedLayoutHelper`), span hit-testing, gutter detector.
- `engine/xray/`: X-Ray domain models, deterministic chapter chunker, local search, word hit-tester (`XRayChunker`, `XRayLocalSearch`).
- `ui/`: `ReaderViewModel` and domain helpers (document open, feeds, books, X-Ray, accounts, hardware keys, sessions).
- `ui/components/`: Canvas icons, favicon badges, formatters, table/embed canvases (`ReaderIcons`, `ReaderTableCanvas`).
- `ui/screens/home/`: Home tabs (`Feed`/`Later`/`Archive`/`Books`), feed directory, book grids/lists, management sheets (`HomeScreen`, `FeedDirectoryTabBody`).
- `ui/screens/reader/`: Reader host, paginated & continuous viewports, page canvas, overlays/sheets, TOC, formatting (`ReaderScreen`, `ReaderImageViewerSheet`, `FormattingSheet`).
- `ui/screens/xray/`: X-Ray config, tabs (`Chapters`/`Recap`/`Index`), entity card, cellular confirm, word lookup (`XRayScreen`, `XRayEntityCardSheet`, `WordLookupSheet`).
- `ui/screens/settings/`: Settings, connected accounts, backend auth (`SettingsScreen`, `AccountsScreen`, `ConnectSourceScreen`).
- `test/`: Unit, Compose UI, and Roborazzi suites (`com.epod.reader.{data,engine,ui,xray,screenshot}`).

## Invariants
- **Sync & Room v14**: Locks `tabSync -> tabFlush -> outboxDb`; `feedPrefetchMutex` never nests in `tabSyncMutex`; `googleProbe -> sem(4) -> diskWrite`. Zero `CASCADE` deletes on X-Ray/directory tables; `UPDATE_PROGRESS` preserves `createdAtMs`; Job 4102 flushes outbox, 4h `FeedSyncScheduler` syncs feeds (8m timeout). RSS directory persists `FeedDestination` (`feedDirectoryLoaded` guard); online-only `FeedManagementDelegate`. Book open/wake/reconnect reconciles remote progress via `RemoteProgressSyncSheet`. Favicons <= 512 px / 256 KB -> 64 px (1 MB / 1k LRU, 24h `.fail`); inline >= `1080×1620`; viewer <= 3200 px.
- **X-Ray**: Lazy in `AppContainer` (never pre-`coreReady`). Key in `epod_reader_xray_encrypted`; `modelId` regex + `addPathSegment` + `SameOriginOnlyTag` + no redirects + 4 MB/16 KB bounds + URL redaction. Text-only `EpubParser` runs pre-HTTP; `XRayChunker` (`xray_content_v2`) drives 8-block rolling window (Wi-Fi `120s`/1% & `openXRay`) or full book (`targetBlocks = null`, Job 4103). Remove download keeps X-Ray; disconnect Books clears it.
- **Engine & UI**: `EpubXmlLite` depth <= 256; tables <= 200r/24c; `ZipIndex` <= 25k; CSS <= 512 KB/8k; 2-LRU EPUB; progressive pagination (`ProvisionalBookPageEstimate`). Tall images (`>= 2.2x` & `> 1.35*H`) split on gutters (`10%`, `1/N`) and open `ReaderImageViewerSheet` (E-Ink `Fit|Width|2x`, Tonal pinch/pan/2x, 2048 px + tile). Every overlay gates `BackHandler` on `LocalEInkRouteActive.current`; Back order `alt -> fn -> link -> share -> tbl -> img -> sheets -> returnAnchor`. EWMA pace (400–4k) + session history (90s/10m) + 15s DB flush.
- **Verify**: `./scripts/verify.sh reader` (`--unit --lint --screenshots`).
