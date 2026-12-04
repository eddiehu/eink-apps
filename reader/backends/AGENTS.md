# Reader Backends (`:reader-backends`, `com.epod.reader.backends`)

Pure JVM Kotlin library (`reader/backends/`) providing normalized sync contracts, credential/account storage, HTTP/rate-limit/transport-guard utilities, and backend adapters. No Android UI or Room dependencies.

## Map (`reader/backends/src/`)
- `api/`: `AssetDownloader`, `BackendInterfaces` (`ReaderBackendProvider`, `FeedBackend`, `LaterBackend`, `BooksBackend`, `BackendRegistry`, `AccountCredentialsUpdater`, `AuthSubmission`, `AuthVerificationResult`), `DefaultBackendRegistry` (`READWISE`, `FEEDBIN`, `GREADER`), `OkHttpAssetDownloader`, `StrictTransportGuardInterceptor` (+ internal `LocalOriginAuthProbeTag`).
- `auth/`: `AccountStoreContracts` (`AccountStore`, `AccountStoreSnapshot`, `CredentialKeyValueStore`, `LegacyReadwiseMigrationSource`, `AccountExtrasReader`), `DefaultAccountStore` (`synchronized` snapshot + legacy Readwise migration + `isLocalOriginAllowed` local HTTP/HTTPS origin allowlist).
- `common/`: `BoundedResponseReader`, `ExternalHttpUrl` (`resolveExternalHttpUrl`), `HashUtils` (`sha256Hex`, `sanitizeToken`, `isLocalOrPrivateHost`, `isAllowedLocalCleartextHost`, `isLoopbackHost`), `HtmlEntities` (`decode`, `escape`), `IsoTimestamps`, `PlainTextSanitizer`, `RateLimitExecutor` (429 + optional 503 backoff), `SharedJson`, `SyncCycleCache`.
- `feedbin/`: `FeedbinApiClient`, `FeedbinBackend`, `FeedbinLinkHeaderParser`, `FeedbinModels`, `FeedbinProvider` (`createFeedbinProvider`).
- `greader/`: `GReaderApiClient`, `GReaderBackend`, `GReaderIdCodec`, `GReaderModels`, `GReaderProvider` (`createGReaderProvider`), `GReaderUrlNormalizer`.
- `model/`: `BackendDomainModels` (`TabSlot`, `ProviderType`, `AccountId`, `LEGACY_READWISE_ACCOUNT_ID`, `GReaderPreset`, `AuthCredentials`, `AccountRecord`, `AuthSpec`, `BackendCapabilities`, `BackendDescriptor`, `buildLocalDocId`, `buildSaveUrlOutboxDocId`), `NormalizedContentModels` (`NormalizedDocument`, `NormalizedBook`, `BackendSyncResult` with `authoritativeUnreadRemoteIds`/`authoritativeStarredRemoteIds`, `RemotePageBatch`, `SavedRemoteDoc`, `TabSyncState`, `BackendException`).
- `readwise/`: `ReadwiseBackend`, `ReadwiseMcpClient`, `ReadwiseModels`, `ReadwiseProvider` (`createReadwiseProvider`, `maskReadwiseToken`), `ReadwiseReaderApiClient`, `ReadwiseTags`.
- `test/`: `AccountStoreTest`, `AssetDownloaderAndCommonTest`, `FeedbinBackendTest`, `GReaderBackendTest`, `ReadwiseBackendTest`, `StrictTransportGuardInterceptorTest`, `SyncCycleCacheTest`.

## Invariants
- **Visibility Firewall**: `:reader-backends` keeps Readwise/Feedbin/GReader DTOs, API clients, and backends `internal`, exposing `createReadwiseProvider`, `createFeedbinProvider`, `createGReaderProvider`, `StrictTransportGuardInterceptor`, `OkHttpAssetDownloader`, and public `api`/`auth`/`common`/`model` contracts.
- **Transport Guard & Local HTTP**: `StrictTransportGuardInterceptor` inspects initial URL, hop URL, and peer `InetAddress` to block `https -> http` & `http -> https` pivots, unregistered local/private HTTP or HTTPS hosts, public -> private SSRF redirects, and DNS rebinding (`0.0.0.0`/`::` rejected).
- **Feedbin & GReader Auth**: Feedbin sends Basic Auth same-origin only (never to `extracted_content_url` or off-origin `Link: rel="next"`), includes `Content-Type: application/json; charset=utf-8` on POST/DELETE, and caches `pagesFeedId` via `AccountExtrasReader`. GReader normalizes URLs per preset, handles `ClientLogin` JSON/text + 1x re-auth persisted via `AccountCredentialsUpdater`, caches write token `T` 15 min, and preserves 24-hex/16-hex IDs in `GReaderIdCodec` before decimal parsing.
- **Readwise Later Sync**: Full/24h Later sweeps always fetch `location=later` & `location=archive` metadata with `withHtmlContent=false` first, then best-effort preload `withHtmlContent=true` per eligible non-`epub`/non-`pdf` category (`>= 2` items, `12M` char RAM budget / `8M` per item), falling back gracefully on `413`/`429`/network errors while still propagating `401`/`403` and cancellation.
- **Verify**:
  ```bash
  cd reader && JAVA_HOME=/tmp/android-toolchain/jdk17 ANDROID_HOME=/tmp/android-toolchain/android-sdk PATH="/tmp/android-toolchain/jdk17/bin:$PATH" ./gradlew :reader-backends:test
  ```
