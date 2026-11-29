# Reader Backends (`:reader-backends`, `com.epod.reader.backends`)

Pure JVM Kotlin library (`reader/backends/`) providing normalized sync contracts, credential/account storage, HTTP/rate-limit utilities, and backend adapters. No Android UI or Room dependencies.

## Map (`reader/backends/src/`)
- `api/`: `AssetDownloader`, `BackendInterfaces` (`ReaderBackendProvider`, `FeedBackend`, `LaterBackend`, `BooksBackend`, `BackendRegistry`, `AccountCredentialsUpdater`, `AuthSubmission`, `AuthVerificationResult`), `DefaultBackendRegistry`, `OkHttpAssetDownloader`.
- `auth/`: `AccountStoreContracts` (`AccountStore`, `AccountStoreSnapshot`, `CredentialKeyValueStore`, `LegacyReadwiseMigrationSource`, `AccountExtrasReader`), `DefaultAccountStore` (`synchronized` snapshot + `CredentialKeyValueStore` + legacy Readwise migration).
- `common/`: `BoundedResponseReader`, `ExternalHttpUrl` (`resolveExternalHttpUrl`, `isLocalOrPrivateHost`), `HashUtils` (`sha256Hex`, `sanitizeReadwiseToken`, `maskReadwiseToken`), `HtmlEntities`, `IsoTimestamps`, `PlainTextSanitizer`, `RateLimitExecutor`, `SharedJson`.
- `model/`: `BackendDomainModels` (`TabSlot`, `ProviderType`, `AccountId`, `GReaderPreset`, `AuthCredentials`, `AccountRecord`, `AuthSpec`, `BackendCapabilities`, `BackendDescriptor`, `buildLocalDocId`, `buildSaveUrlOutboxDocId`), `NormalizedContentModels` (`NormalizedDocument`, `NormalizedBook`, `NormalizedArticleLocation`, `NormalizedBookShelf`, `ExtractedArticleContent`, `BulkMutationOutcome`, `BookSessionRecord`, `BackendSyncResult`, `RemotePageBatch`, `SavedRemoteDoc`, `TabSyncState`, `BackendException`).
- `readwise/`: `ReadwiseBackend` (`FEED_CAPABILITIES`, `LATER_CAPABILITIES`, `BOOKS_CAPABILITIES`), `ReadwiseMcpClient`, `ReadwiseModels`, `ReadwiseProvider`, `ReadwiseReaderApiClient`, `ReadwiseTags`.
- `test/`: `AssetDownloaderAndCommonTest`, `AccountStoreTest`, `ReadwiseBackendTest`.

## Invariants
- **Auth & Accounts**: `DefaultAccountStore` stores encrypted JSON snapshots via `CredentialKeyValueStore`, migrates legacy Readwise credentials once (`useBareLocalIds = true` for `readwise_legacy`, scoped `<accountId>:<remoteId>` for new accounts), allows `http://` only for private/local GReader hosts, and exposes `needsReauth` state.
- **Security & Networking**: `OkHttpAssetDownloader` withholds account credentials on cross-origin/S3 redirects, enforces response byte caps (`BoundedResponseReader`), and honors `429 Retry-After` via `RateLimitExecutor`.
- **Stage 1 Registry**: `DefaultBackendRegistry` registers `ReadwiseProvider` only (`ProviderType.READWISE`); Feedbin/GReader models exist as contracts without registered production providers yet.
- **Verify**:
  ```bash
  cd reader && JAVA_HOME=/tmp/android-toolchain/jdk17 ANDROID_HOME=/tmp/android-toolchain/android-sdk PATH="/tmp/android-toolchain/jdk17/bin:$PATH" ./gradlew :reader-backends:test
  ```
