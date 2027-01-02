# Reader Backends (`:reader-backends`, `com.epod.reader.backends`)

Pure-JVM Kotlin library (`reader/backends/`) providing normalized sync contracts, account/credential storage, rate-limited HTTP & transport guards, and backend adapters (zero Android UI or Room dependencies; uses `:core-common`).

## Map (`reader/backends/src/main/kotlin/com/epod/reader/backends/`)
- `api/`: Public sync interfaces (`FeedBackend`, `LaterBackend`, `BooksBackend`, `ReaderBackendProvider`, `BackendRegistry`), OkHttp asset downloader, and `StrictTransportGuardInterceptor` (`SameOriginOnlyTag`, `AuthorizedLocalOriginTag`).
- `auth/`: Account store contracts and `DefaultAccountStore` (thread-safe snapshot, legacy Readwise migration, authorized local-origin tracking).
- `common/`: Shared URL/hash/timestamp/JSON/sanitization utilities, `RateLimitExecutor`, `SyncCycleCache`, and internal `ServerUrlNormalizer`.
- `model/`: Public domain models (`TabSlot`, `ProviderType`, `AccountRecord`, `BackendCapabilities`, `NormalizedDocument`, `NormalizedBook`, `FeedDirectorySnapshot`, `BackendSyncResult`, `BackendException`).
- `readwise/`: Internal Readwise Reader/MCP API client, mappers, books sync delegate, backend, and `createReadwiseProvider` / `maskReadwiseToken`.
- `feedbin/`: Internal Feedbin v2 API client, Link-header pagination parser, entry mappers (`FeedbinEntryMappers`), directory/management delegate (`FeedbinDirectoryAndManagementDelegate`), backend, and `createFeedbinProvider`.
- `greader/`: Internal Google Reader API client + write executor (`GReaderWriteExecutor`), hex ID codec, URL normalizer, backend, and `createGReaderProvider`.
- `miniflux/`: Internal Miniflux v1 API client, URL normalizer, mappers, directory/management delegate (`MinifluxDirectoryAndManagementDelegate`), account extras store (`MinifluxAccountExtrasStore`), backend, and `createMinifluxProvider`.
- `test/`: Pure-JVM unit & MockWebServer suites for account store, transport guard, asset downloader, and all 4 backends.

## Invariants
- **Visibility Firewall**: Keep all Readwise/Feedbin/GReader/Miniflux DTOs, API clients, and backend implementations `internal`. Export only `create*Provider`, `StrictTransportGuardInterceptor`, `SameOriginOnlyTag`, `OkHttpAssetDownloader`, and public `api`/`auth`/`common`/`model` contracts.
- **Transport Guard & Error Mapping**: `StrictTransportGuardInterceptor` checks URL, redirect hops, and peer `InetAddress` to block `https <-> http` downgrades, unregistered local/private origins, non-probe local calls missing `AuthorizedLocalOriginTag`, public -> private redirects, and DNS rebinding (`0.0.0.0`/`::`). Keep `mapStandardHttpError` (`401`/`403` -> `Unauthorized`), `OkHttpAssetDownloader.mapAssetHttpError` (`401` only), and `FeedbinApiClient.mapNonAuthError` (`401`/`403` -> `PermanentProtocol`) distinct.
- **Feedbin & GReader**: `FeedBackend.syncFeed` streams HTML via `onHtmlChunk` (clearing `htmlContent` on returned docs), attaches `feedDirectory`, and supports online feed/folder management. Feedbin sends same-origin Basic Auth, fetches `/v2/taggings.json` only on Feed sync/directory, handles `300` discovery, caps `MAX_FEED_UNREAD_IDS = 10_000` / `MAX_MISSING_UNREAD_IDS = 500` / `MAX_STORED_EXTRA_IDS = 10_000`. GReader supports `ClientLogin` + 1x re-auth, caches write token `T` for 15m (1x bad-token retry), preserves 24/16-hex IDs, and caps `MAX_UNREAD_ID_PAGES = 20` / `MAX_STORED_EXTRA_IDS = 20_000`.
- **Miniflux**: Uses `X-Auth-Token` same-origin only (`SameOriginOnlyTag` + local origin tags), rejects `/v1/me` without `id > 0` & username. Full sync streams 100-entry pages (`globally_visible=true`), emits `"$sec:$offset"` cursors (`+1s`); incremental sync streams `changed_after` (120s overlap + `needsFullResync` guard) + `after_entry_id`. Excludes `hide_globally` feeds/categories; `fetchArticlesHtmlByIds` runs with `Semaphore(4)` fail-soft; supports full-text (`fetch-content?update_content=true`), `crawler` flag, and public share URLs (cap 200).
- **Readwise**: `toNormalizedArticle` populates `seenAtMs` from `firstOpenedAt`; `ReadwiseTags` maps favorites to `"favorite"`; `updateProgress`/`updateBookProgress` guard stale PATCHes via `updated_at`; Later sweeps preload `withHtmlContent = true` (`>= 2` items, `12M`/`8M` budget).
- **Verify**: `./scripts/verify.sh reader --unit` (or `cd reader && ./gradlew :reader-backends:test`).
