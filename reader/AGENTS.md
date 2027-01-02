# Reader (`com.epod.reader`)

Multi-backend RSS, Read-Later & EPUB e-reader depending on `:core-eink` (`core-eink/AGENTS.md`), `:core-common` (`core-common/AGENTS.md`), and `:reader-backends` (`reader/backends/AGENTS.md`).

## Map (`reader/app/src/main/kotlin/com/epod/reader/`)
- Root: `ReaderApplication`, `AppContainer` (DI + prewarm), `MainActivity`, `ReaderAppShell`, `baseline-prof.txt`.
- `data/db/`: Room v14 schema, DAOs, feed/book organizers (`ReaderDatabase`, `ReaderDaos`).
- `data/prefs/`: Sub-interfaces behind `AppPreferences`, credentials, Readwise migration, pace/session trackers.
- `data/sync/`: Multi-tab sync, mutation/feed-mgmt delegates, outbox flush, reconciler, JobServices (`SyncCoordinator`).
- `data/content/`: HTML/EPUB downloaders, persistence, inline/prefetch/animated/viewer caches, monochrome artwork repo (`ContentDownloadManager`).
- `data/favicon/`: Favicon resolver, ICO decoder, transcoder, disk store & cache (`FaviconCacheRepository`).
- `data/xray/`: Gemini X-Ray client (+ prompts/parser), encrypted key store, retry, rolling indexer & JobService (`XRayBookIndexer`).
- `engine/model/`: Document blocks, page layout models, formatting (`DocModels`, `PageLayoutModels`, `ReaderFormatting`).
- `engine/html/`: Tokenizer, HTML block parser (+ media/table/inline helpers), CSS cascade, footnotes, embeds, GIF frames.
- `engine/epub/`: Streaming ZIP/OPF/TOC/CSS/SVG EPUB parser (`EpubParser`, `EpubXmlLite`) & remote OPF sniffer.
- `engine/table/`: HTML table parser + grid/stacked inline & viewer engines (`HtmlTableParser`, `TableLayoutEngine`).
- `engine/layout/`: `StaticLayout` measurer + spannable builder, pagination (+ image/embed helpers), hit-testing, gutter detector (`PageLayoutEngine`).
- `engine/xray/`: X-Ray models, deterministic chunker, local search, word hit-tester (`XRayChunker`).
- `ui/`: `ReaderViewModel` exposing facades (`readerActions`, `feedDirectoryActions`, `booksActions`, `xrayActions`, `accountActions`, `appearanceActions`, `media`).
- `ui/state/`: `ReaderUiModels`, `ReaderStateObserver`, `ReaderMediaFacade`.
- `ui/home/`: Home delegates, feed directory/books/pagination/scroll helpers, seen & favorite queues.
- `ui/reader/`: Split reader controllers (`ReaderDocumentSessionLoader`, `ReaderPaginationNavigator`, `ReaderOverlayAndViewerController`, `ReaderDocumentActionsController`, `ReaderRemoteProgressController`), actions/appearance facades, session & hardware-key handlers.
- `ui/xray/`: `XRayController`, `XRayConfigController`, `XRayReaderController`.
- `ui/account/`: `AccountConnectionController`.
- `ui/components/`: Icons, favicon badges, formatters, embed & table canvases (+ hit-test, wide overlay, `*Previews.kt`).
- `ui/screens/home/`: `HomeScreenContracts`, `HomeScreen`, `HomeTabBodies`, `HomeOverlaySheetsHost`, `FeedDirectoryTabBody`, book grids/lists, sheets (`*Previews.kt`).
- `ui/screens/reader/`: `ReaderScreenContracts`, `ReaderScreen`, viewports, `ReaderOverlaysHost`, `ReaderPageCanvas` (+ hit-test/GIF), overlay/status/action bars, `ReaderImageViewerSheet` & `ReaderTableViewerSheet` (+ EInk/Tonal bodies), TOC, `FormattingSheet` (`*Previews.kt`).
- `ui/screens/xray/`: X-Ray config, tabs, entity card, cellular confirm, word lookup (`XRayScreen`, `WordLookupSheet`, `*Previews.kt`).
- `ui/screens/settings/`: Settings, accounts, backend auth (`SettingsScreen`, `AccountsScreen`, `ConnectSourceScreen`, `*Previews.kt`).
- `test/`: Unit, Compose UI, and Roborazzi suites (`com.epod.reader.{data,engine,ui,xray,screenshot}`).

## Invariants
- **Sync & Room v14**: Locks `tabSync -> tabFlush -> outboxDb`; `feedPrefetchMutex` never nests in `tabSyncMutex`; `googleProbe -> sem(4) -> diskWrite`. Zero `CASCADE` deletes on X-Ray/directory tables; `UPDATE_PROGRESS` preserves `createdAtMs`; Job 4102 flushes outbox, 4h `FeedSyncScheduler` syncs feeds (8m timeout). RSS directory persists `FeedDestination` (`feedDirectoryLoaded` guard); online-only `FeedManagementDelegate`. Book open/wake/reconnect reconciles remote progress via `RemoteProgressSyncSheet`. Favicons <= 512 px / 256 KB -> 64 px (1 MB / 1k LRU, 24h `.fail`); inline >= `1080×1620`; viewer <= 3200 px.
- **X-Ray**: Lazy in `AppContainer` (never pre-`coreReady`). Key in `epod_reader_xray_encrypted`; `modelId` regex + `addPathSegment` + `SameOriginOnlyTag` + no redirects + 4 MB/16 KB bounds + URL redaction. Text-only `EpubParser` runs pre-HTTP; `XRayChunker` (`xray_content_v2`) drives 8-block rolling window (Wi-Fi `120s`/1% & `openXRay`) or full book (`targetBlocks = null`, Job 4103). Remove download keeps X-Ray; disconnect Books clears it.
- **Engine & UI**: `EpubXmlLite` depth <= 256; tables <= 200r/24c; `ZipIndex` <= 25k; CSS <= 512 KB/8k; 2-LRU EPUB; progressive pagination (`ProvisionalBookPageEstimate`). Tall images (`>= 2.2x` & `> 1.35*H`) split on gutters (`10%`, `1/N`) and open `ReaderImageViewerSheet` (E-Ink `Fit|Width|2x`, Tonal pinch/pan/2x, 2048 px + tile). Every overlay gates `BackHandler` on `LocalEInkRouteActive.current`; Back order `alt -> fn -> link -> share -> tbl -> img -> sheets -> returnAnchor`. EWMA pace (400–4k) + session history (90s/10m) + 15s DB flush.
- **Verify**: `./scripts/verify.sh reader` (`--unit --lint --screenshots`).
