> **SHIPPED / Historical Spec**: Implemented and superseded by [reader/AGENTS.md](../AGENTS.md) and [reader/backends/AGENTS.md](../backends/AGENTS.md) (Room is now v9). Kept for historical design context.

# Reader Multi-Backend Architecture & Implementation Specification

**Target Codebase:** `epod-apps/reader` (inspected at commit `2afb049`)  
**Target Hardware:** Mudita Kompakt (`480 × 800 px`, `240 dpi` / `320 × 533 dp`, API 31, zero GMS) + Non-E-Ink phone/tablet layouts (`minSdk = 28`, `compileSdk = 34`, Java 17)  
**Primary Objective:** Decouple `reader/` from hardcoded Readwise API/MCP assumptions into a clean, modular multi-backend architecture supporting independent per-tab backends (`Feed`, `Later`, `Books`), zero-loss upgrade for existing Readwise users, Feedbin v2 + Google Reader API support in Stage 2, and zero-migration favicon hooks for Stage 3.

---

## 1. Overview & 3-Stage Roadmap

Currently (`ReaderDatabase` v7, `AppContainer.kt`, `SyncCoordinator.kt`), `reader/app` couples UI, persistence, sync orchestration, and networking directly to a single Readwise access token (`epod_reader_auth_encrypted` / `readwise_access_token`) via `ReadwiseReaderApiClient` and `ReadwiseMcpClient`, gated behind a blocking `AppRoute.Login` (`LoginScreen.kt`).

| Stage | Scope | Key Deliverables | Exit / Parity Gate |
|---|---|---|---|
| **Stage 1: Decouple & Modularize (Readwise Parity)** | Extract `:reader-backends`, decouple per-tab orchestration, remove login wall, add `Accounts` UI, migrate v7→v8 DB/auth | • Pure Kotlin JVM module `:reader-backends` (`reader/backends/`)<br>• Multi-account `AccountStore` + `BackendRegistry` + normalized contracts<br>• Room `v7 → v8` (`tabSlot`, `providerId`, `accountId`, `remoteId`, `isFullTextFetched`, `extractedContentUrl`, favicon hooks)<br>• Zero-loss migration of legacy Readwise token, DB rows, outbox, files, book sessions<br>• Remove `AppRoute.Login` & `LoginScreen.kt`; per-tab onboarding (`Login to <Source>` / `Use <Source>`)<br>• `AccountsScreen` (`AppRoute.Accounts`) + `ConnectSourceScreen` (`AppRoute.ConnectSource`)<br>• Backwards-compatible `EInkSettingsScaffold` extension (`podcasts/` unaffected)<br>• Migrate `ContentDownloadManager`, `MonochromeArtworkRepository`, `EpubRemoteOpfSniffer`, `ReaderTestFakes` off `ReaderApi`<br>• Per-tab sync mutexes, tab epochs, pure `isFavorite`, `"Save to Later"` toast when unconfigured<br>• Update `scripts/check-docs.sh`, `reader/AGENTS.md`, `reader/README.md`, `core-eink/AGENTS.md`, + add `reader/backends/AGENTS.md` | 100% Readwise parity across Feed, Later/Archive, Books/MCP/Range-OPF; all existing + new migration/isolation tests pass; `podcasts/` + `core-eink/` + `check-docs.sh` green |
| **Stage 2: New Backends (Feedbin v2 & Google Reader)** | Implement `FeedbinBackend` (Feed + Later via Pages) and `GReaderBackend` (Feed) + manual full-text fetch | • `FeedbinBackend` (`GET /v2/authentication.json`, subscriptions, `icons.json`, unread/starred, entries `mode=extended`, Pages via `POST /v2/pages.json`)<br>• Manual `"Fetch Full Article"` action in Reader UI via `extracted_content_url` (no Basic Auth header, 1x expired URL refresh, RSS fallback)<br>• `GReaderBackend` (`FreshRSS`, `BazQux`, `Miniflux`, `The Old Reader`, `Custom` presets; `ClientLogin`, `token` TTL + 1x refresh, `subscription/list`, `stream/items/ids`, `stream/items/contents`, `edit-tag`, ID canonicalizer)<br>• LAN/homelab HTTP vs public HTTPS URL security guard | MockWebServer protocol suites, cross-backend Save to Later (`Feedbin`/`GReader` → `Readwise`/`Feedbin Pages`), offline RSS HTML caching, and full-text upgrade tests pass |
| **Stage 3: Favicon Display** | Render source favicons in Feed/Later/Archive rows (E-Ink & Non-E-Ink); detailed spec in [stage3-favicons.md](./stage3-favicons.md) | • Wholly inside `reader/app` (zero Room migration, zero `:core-eink` or `:reader-backends` edits)<br>• Chain: `sourceIconUrl` → Google `s2/favicons` (`sz=64`, `nxdomain.invalid` default-globe SHA-256 filter w/ 30d `AppPreferences` TTL) → `Canvas` monogram<br>• `FaviconCacheRepository` (`filesDir/favicons/`, pure-Kotlin `IcoDecoder`, `64×64` `.mono.png` / `.color_icon.png`, `1 MB` RAM LRU, `FaviconBitmap` dark-plate detection, Wi-Fi-only exempt, `0 Hz` screen-off + page-batch fetch)<br>• Inline `18.dp` `ArticleRow` placement (unmasked native-shape `ContentScale.Fit` for loaded bitmaps; `RoundedCornerShape(4.dp)` for Non-E-Ink dark `#FFFFFF` backing and monograms, borderless E-Ink), zero `SettingsScreen.kt` toggle | `320 × 533 dp` Kompakt row height invariant (`HomeLayoutMetrics.kt`: `computeArticleMetaRowHeightDp` `max(17sp, 18dp)`, `computeArticleMinSlotDp` `37sp + metaRowDp + 8dp`, `37sp`/`57sp`/`74sp + metaRowDp`), crisp Day/Night & Non-E-Ink contrast without photo inversion |

---

## 2. Non-Negotiable `epod-apps` / Kompakt Invariants & Repo Tooling

Every change across `:reader-backends`, `:app`, and `:core-eink` must preserve the following repository invariants:

1. **Zero Material / AppCompat**: Build UI exclusively on `androidx.compose.foundation` (`BasicText`, `Box`, `Row`, `Column`, `Canvas`) and `:core-eink` primitives (`EInkPrimitives.kt`, `EInkTextField.kt`, `EInkDropdown.kt`, `EInkSettingsScaffold.kt`).
2. **Strict Palette & Style Tokens**: Use `EInkTheme.colors` (`DayEInkColors`, `NightEInkColors`, and the 6 Non-E-Ink themes in `LightColorTheme` / `DarkColorTheme`) and `EInkTheme.style` (`StrictEInkStyle` vs `TonalNonEInkStyle`). Use `colors.inkSecondary`, `colors.danger`, `colors.accent`, and `EInkButtonTone`. Never hardcode gray fills/borders, gradients, or elevation shadows in E-Ink mode.
3. **Zero Motion & Ripples**: Always use `eInkClickable` / `eInkCombinedClickable` (`indication = null` when `!style.usePressIndication`), preserve `LocalOverscrollConfiguration provides null` in E-Ink mode, and forbid Compose animations/transitions/shimmers.
4. **Static Text Cursors & Autofill**: All credential inputs must use `EInkTextField` (suppresses Compose's 2 Hz cursor blink coroutine via `Color.Unspecified` and draws a static cursor when `!style.useNativeCursorBlink`) with appropriate `EInkAutofillType` (`Username`, `EmailAddress`, `Password`) and `imePadding()`.
5. **`320 × 533 dp` Kompakt Viewport Fit**: All new/modified screens (`HomeScreen` unconfigured state, `ConnectSourceScreen`, `AccountsScreen`, updated `ReaderBottomOverlayBar`, `SettingsScreen`) must fit `320 × 533 dp` without clipping or overlapping controls, verified via `@Preview` / `KompaktPreviewContainer`.
6. **0 Hz Screen-Off Discipline & Cold Start**: Gate any UI timers (such as toast auto-dismissal) cleanly; keep `Application.onCreate()` non-blocking (`AppContainer.prewarmAsync()` on `Dispatchers.IO`) and preserve `reportFullyDrawn()` after Frame 1 in `MainActivity`. AccountStore legacy migration runs on `Dispatchers.IO` inside `prewarmAsync()`.
7. **Credential Storage Safety**: Never persist tokens or passwords to plaintext `SharedPreferences`. All account credentials route through `EncryptedSharedPreferencesFactory.openOrFallback(...)` (Keystore corruption recovery + `EphemeralMemorySharedPreferences` fallback).
8. **Settings Layout & `check-docs.sh` Compliance**:
   - Keep **zero** `EInkDivider` references inside `*SettingsScreen*.kt` (`reader/.../SettingsScreen.kt` and `podcasts/.../SettingsScreen.kt`). `EInkSettingsScaffold.kt` owns the two `1.dp` group dividers and pins `Dev Settings` last.
   - `podcasts/app/src/main/kotlin/com/epod/podcasts/ui/screens/SettingsScreen.kt` must continue compiling and rendering its inline `ACCOUNT` + `Sign Out` section unchanged with zero signature breaks.
   - **Mandatory Stage 1 Tooling Update (`scripts/check-docs.sh` + `AGENTS.md`)**:
     - Create `reader/backends/AGENTS.md` (`< 6,000` bytes, no `---` YAML frontmatter) mapping every `.kt` file in `reader/backends/src/main/kotlin` and `reader/backends/src/test/kotlin`.
     - Update `scripts/check-docs.sh`:
       - Add `"reader/backends/AGENTS.md"` to `AGENTS_FILES` and `TOKEN_CHECK_DOCS`.
       - Add `("reader/backends/AGENTS.md", [repo_root / "reader" / "backends" / "src" / "main" / "kotlin", repo_root / "reader" / "backends" / "src" / "test" / "kotlin"])` to `module_map_targets`.
     - **CRITICAL `MAX_AGENTS_BYTES = 6000` Headroom Warning**: Currently `core-eink/AGENTS.md` is **`5,996 / 6,000` bytes** (`4 B` headroom) and `reader/AGENTS.md` is **`5,973 / 6,000` bytes** (`27 B` headroom)! You **must** tighten existing bullets in place (moving Readwise API entries out of `reader/AGENTS.md` into `reader/backends/AGENTS.md` frees space in `reader/AGENTS.md`, while `core-eink/AGENTS.md` must compress existing prose in place) and remove `LoginScreen` token references from BOTH `reader/AGENTS.md` and `reader/README.md` (`check-docs.sh` `[stale-doc-token]`), then verify `./scripts/check-docs.sh`.

---

## 3. 2-Module Gradle Architecture (`:app` + `:reader-backends` + `:core-eink`)

### 3.1 Dependency Graph & Rationale

```
               ┌──────────────────────────────┐
               │        reader:app            │
               │ (Compose UI, Room, Work/Job, │
               │  SyncCoordinator, Engine)    │
               └──────┬────────────────┬──────┘
                      │                │
       implementation │                │ implementation
                      ▼                ▼
       ┌──────────────────────┐  ┌────────────────────────────────┐
       │     :core-eink       │  │       :reader-backends         │
       │ (Android Library:    │  │ (Pure Kotlin JVM Library:      │
       │  Compose UI, Theme,  │  │  Contracts, AccountStore,      │
       │  EncryptedPrefs,     │  │  Readwise/Feedbin/GReader      │
       │  SafeKey, Artwork)   │  │  Clients, HtmlEntities,        │
       └──────────────────────┘  │  PlainTextSanitizer,           │
                                 │  resolveExternalHttpUrl)       │
                                 └────────────────────────────────┘
```

**Why `:reader-backends` is a pure Kotlin JVM module (`org.jetbrains.kotlin.jvm`) with ZERO `:core-eink` and ZERO Android dependencies:**
1. `:core-eink` (`core-eink/build.gradle.kts`) applies `com.android.library` + `kotlin.compose` and depends on `androidx.compose.*`. If `:reader-backends` depended on `:core-eink`, Compose UI and Android framework types would leak onto `:reader-backends`'s classpath.
2. Keeping `:reader-backends` pure Kotlin JVM enforces at compile time that zero `Context`, `SharedPreferences`, `android.os.Build`, `android.util.Log`, or Compose types can enter provider adapters or protocol code.
3. Credential persistence (`EncryptedSharedPreferencesFactory`) is bridged via a pure Kotlin `CredentialKeyValueStore` interface implemented in `:app` (`AndroidCredentialKeyValueStore`), and device metadata (`Build.MODEL`, `Build.MANUFACTURER`) is constructor-injected into `ReadwiseMcpClient` from `AppContainer`.
4. Unit tests in `:reader-backends` run on pure JVM with `MockWebServer` and real `java.net.URI` / `MessageDigest` without Android `isReturnDefaultValues` stubbing.

### 3.2 Exact Gradle Wiring

1. **`reader/settings.gradle.kts`**:
   ```kotlin
   rootProject.name = "epod-reader"
   include(":app")
   include(":reader-backends")
   project(":reader-backends").projectDir = file("backends")
   include(":core-eink")
   project(":core-eink").projectDir = file("../core-eink")
   ```
2. **`reader/gradle/libs.versions.toml`**:
   Add under `[plugins]`:
   ```toml
   kotlin-jvm = { id = "org.jetbrains.kotlin.jvm", version.ref = "kotlin" }
   ```
   *(Uses existing `kotlin = "2.0.21"`, `coroutines = "1.8.1"`, `serializationJson = "1.7.3"`, `okhttp = "4.12.0"`, `junit = "4.13.2"`.)*
3. **`reader/build.gradle.kts`**:
   Add:
   ```kotlin
   alias(libs.plugins.kotlin.jvm) apply false
   ```
4. **`reader/backends/build.gradle.kts`**:
   ```kotlin
   import java.time.Duration
   import org.jetbrains.kotlin.gradle.dsl.JvmTarget

   plugins {
       alias(libs.plugins.kotlin.jvm)
       alias(libs.plugins.kotlin.serialization)
   }

   java {
       sourceCompatibility = JavaVersion.VERSION_17
       targetCompatibility = JavaVersion.VERSION_17
   }

   kotlin {
       compilerOptions {
           jvmTarget.set(JvmTarget.JVM_17)
       }
   }

   dependencies {
       implementation(libs.kotlinx.coroutines.core)
       implementation(libs.kotlinx.serialization.json)
       implementation(libs.okhttp)

       testImplementation(libs.junit)
       testImplementation(libs.kotlinx.coroutines.test)
       testImplementation(libs.okhttp.mockwebserver)
   }

   tasks.withType<Test>().configureEach {
       timeout.set(Duration.ofMinutes(2))
   }

   // Lifecycle aliases so root `reader/` CI (`./gradlew testDebugUnitTest lintDebug`)
   // and release workflow (`./gradlew testReleaseUnitTest assembleRelease`) automatically
   // execute `:reader-backends:test` without skipping JVM backend tests.
   tasks.register("testDebugUnitTest") {
       dependsOn(tasks.named("test"))
   }
   tasks.register("testReleaseUnitTest") {
       dependsOn(tasks.named("test"))
   }
   tasks.register("lintDebug") {
       dependsOn(tasks.named("check"))
   }
   ```
5. **`reader/app/build.gradle.kts`**:
   Add `implementation(project(":reader-backends"))` inside `dependencies { ... }`.
6. **R8 / ProGuard Consumer Rules (`release` uses `isMinifyEnabled = true`)**:
   - Create `reader/backends/src/main/resources/META-INF/proguard/reader-backends.pro`:
     ```proguard
     -keepattributes *Annotation*, InnerClasses
     -keep,includedescriptorclasses class com.epod.reader.backends.**$$serializer { *; }
     -keepclassmembers class com.epod.reader.backends.** {
         *** Companion;
     }
     -keepclasseswithmembers class com.epod.reader.backends.** {
         kotlinx.serialization.KSerializer serializer(...);
     }
     ```
   - Also keep `reader/app/proguard-rules.pro` rules covering `com.epod.reader.**` (which already matches `com.epod.reader.backends.**`, plus `kotlinx.serialization.json.**`).

### 3.3 Strict Visibility & Package Firewall

| Layer / Package | Visibility | Contents |
|---|---|---|
| `com.epod.reader.backends.model` | **`public`** | `TabSlot`, `ProviderType`, `AccountId`, `AccountRecord`, `AuthSpec`, `AuthCredentials`, `BackendDescriptor`, `BackendCapabilities`, `NormalizedDocument`, `NormalizedFeed`, `NormalizedBook`, `NormalizedBookShelf`, `BookSessionRecord`, `BackendSyncResult`, `RemotePageBatch`, `SavedRemoteDoc`, `ExtractedArticleContent`, `BackendException`, `TabSyncState`, `BackendHandle` |
| `com.epod.reader.backends.api` | **`public`** | `FeedBackend`, `LaterBackend`, `BooksBackend`, `AssetDownloader`, `OkHttpAssetDownloader`, `AccountCredentialsUpdater`, `BackendRegistry`, `DefaultBackendRegistry`, `ReaderBackendProvider` |
| `com.epod.reader.backends.auth` | **`public`** | `AccountStore`, `AccountStoreSnapshot`, `DefaultAccountStore`, `CredentialKeyValueStore`, `LegacyReadwiseMigrationData`, `LegacyReadwiseMigrationSource`, `TabSyncStateStore` |
| `com.epod.reader.backends.common` | **`public`** | `SharedJson` (lenient JSON instance replacing `ReadwiseJson` in `:app`), `IsoTimestamps` (ISO-8601 & numeric timestamp helpers replacing `ReadwiseTimestamps` in `:app`), `HtmlEntities` (from `HtmlBlockParser.kt`), `PlainTextSanitizer` (from `ReadwiseModels.kt`), `resolveExternalHttpUrl` (from `DocModels.kt`) — shared by `HtmlBlockParser`, `MarkupTokenizer`, `EpubParser`, `CatalogReconciler`, `ContentDownloadManager`, `ReaderPageCanvas`, `EmbedClassifier`, `ReaderScreen`, `ReadingSessionTracker`, `SyncOutboxProcessor`, `ReaderViewModel` |
| `com.epod.reader.backends.common` | **`internal`** | `RateLimitExecutor` (shared per-account `cooldownUntilMs` + `429 Retry-After` / backoff), `BoundedResponseReader` |
| `com.epod.reader.backends.readwise` | **`internal`** (except `createReadwiseProvider(...)`) | `ReadwiseReaderApiClient`, `ReadwiseMcpClient`, `ReadwiseModels`, `ReadwiseTags` (`"favorites"` tag mapping), `ReadwiseBackend` (implementing `FeedBackend`, `LaterBackend`, `BooksBackend`) |
| `com.epod.reader.backends.feedbin` | **`internal`** (except `createFeedbinProvider(...)`) | `FeedbinApiClient`, `FeedbinModels`, `FeedbinLinkHeaderParser`, `FeedbinBackend` (implementing `FeedBackend`, `LaterBackend`) |
| `com.epod.reader.backends.greader` | **`internal`** (except `createGReaderProvider(...)`) | `GReaderApiClient`, `GReaderModels`, `GReaderPreset`, `GReaderUrlNormalizer`, `GReaderIdCodec`, `GReaderBackend` (implementing `FeedBackend`) |

**Firewall Rule**: `:app` must NEVER reference Readwise DTOs (`ReaderApiDocument`, `ReadwiseBook`, `ReadwiseTags`, `ReadwiseApiException`), Feedbin DTOs, or GReader DTOs. All Readwise `"favorites"` tag mechanics and MCP JSON-RPC details remain `internal` inside `:reader-backends`. All `:app` callers in both `main/` and `test/` (`FavoriteMutationQueue`, `ReaderViewModel.toggleBookFavorite`, `ReadingSessionTracker`, `EpubRemoteOpfSniffer`, `ReaderTestFakes`, and the migrated unit test suites in `§9.1`) must migrate onto `:reader-backends` `public` contracts.

---

## 4. Normalized Backend Contracts & Room v7→v8 Migration

### 4.1 Core Domain & Credential Contracts (`:reader-backends`)

```kotlin
package com.epod.reader.backends.model

import kotlinx.serialization.Serializable

@Serializable
enum class TabSlot {
    FEED,
    LATER,
    BOOKS;

    fun toDocumentKind(): String = when (this) {
        FEED, LATER -> "ARTICLE"
        BOOKS -> "BOOK"
    }
}

@Serializable
enum class ProviderType(
    val id: String,
    val displayName: String,
    val supportedTabs: Set<TabSlot>,
) {
    READWISE("readwise", "Readwise", setOf(TabSlot.FEED, TabSlot.LATER, TabSlot.BOOKS)),
    FEEDBIN("feedbin", "Feedbin", setOf(TabSlot.FEED, TabSlot.LATER)),
    GREADER("greader", "Google Reader", setOf(TabSlot.FEED));

    companion object {
        fun fromId(id: String?): ProviderType? =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) }
    }
}

@JvmInline
@Serializable
value class AccountId(val value: String) {
    init {
        require(value.isNotBlank()) { "AccountId must not be blank" }
    }
}

@Serializable
enum class GReaderPreset(
    val id: String,
    val label: String,
    val defaultBaseUrl: String?,
) {
    FRESHRSS("freshrss", "FreshRSS", null),
    BAZQUX("bazqux", "BazQux", "https://bazqux.com"),
    MINIFLUX("miniflux", "Miniflux", null),
    THE_OLD_READER("theoldreader", "The Old Reader", "https://theoldreader.com"),
    CUSTOM("custom", "Custom Server", null),
}

@Serializable
sealed interface AuthCredentials {
    @Serializable
    data class ReadwiseToken(
        val token: String,
        val tokenSha256: String = "",
    ) : AuthCredentials

    @Serializable
    data class FeedbinBasic(
        val email: String,
        val password: String,
    ) : AuthCredentials

    @Serializable
    data class GReaderAuth(
        val preset: GReaderPreset,
        val serverBaseUrl: String, // normalized base URL used for API calls
        val username: String,
        val password: String,
        val authToken: String,     // ClientLogin "Auth=..." token
    ) : AuthCredentials
}

@Serializable
data class AccountRecord(
    val id: AccountId,
    val provider: ProviderType,
    val displayLabel: String,          // e.g. "user@example.com", "rss.host.tld", "Token ••••4f9a"
    val serverHost: String? = null,    // e.g. "readwise.io", "api.feedbin.com", "rss.example.com"
    val credentials: AuthCredentials,
    val needsReauth: Boolean = false,
    val useBareLocalIds: Boolean = false, // true ONLY for migrated v7 readwise_legacy account
    val createdAtMs: Long = 0L,
)

sealed interface AuthSpec {
    data class TokenAuth(
        val tokenLabel: String = "ACCESS TOKEN",
        val helperText: String,
        val allowPasteButton: Boolean = true,
    ) : AuthSpec

    data class BasicAuth(
        val usernameLabel: String = "EMAIL",
        val passwordLabel: String = "PASSWORD",
        val helperText: String,
    ) : AuthSpec

    data class GReaderLogin(
        val presets: List<GReaderPreset> = GReaderPreset.entries,
        val helperText: String,
    ) : AuthSpec
}

data class BackendCapabilities(
    val supportsRemoteProgressSync: Boolean,
    val canMoveFromFeedInPlace: Boolean,
    val supportsManualFullTextFetch: Boolean,
    val supportsReadingSessions: Boolean,
    val supportsLoadMoreHistory: Boolean,
    val supportsArchive: Boolean,
    val supportsFavorites: Boolean,
    val supportsFavicons: Boolean,
    val supportsSaveUrl: Boolean,
)

data class BackendDescriptor(
    val provider: ProviderType,
    val displayName: String,
    val supportedTabs: Set<TabSlot>,
    val authSpec: AuthSpec,
    val capabilitiesByTab: Map<TabSlot, BackendCapabilities>,
)
```

#### Capability Matrix Across Providers & Tabs

| Capability | Readwise (`FEED`) | Readwise (`LATER`) | Readwise (`BOOKS`) | Feedbin (`FEED`) | Feedbin (`LATER` Pages) | GReader (`FEED`) |
|---|---|---|---|---|---|---|
| `supportsRemoteProgressSync` | `true` | `true` | `true` | `false` | `false` | `false` |
| `canMoveFromFeedInPlace` | `true` | `true` | `false` | `false` | `false` | `false` |
| `supportsManualFullTextFetch` | `false` | `false` | `false` | `true` | `true` | `false` |
| `supportsReadingSessions` | `false` | `false` | `true` | `false` | `false` | `false` |
| `supportsLoadMoreHistory` | `true` (Seen) | `true` (Archive) | `false` | `false` | `true` (Archive) | `true` (Seen) |
| `supportsArchive` | `true` | `true` | `true` | `false` | `true` | `false` |
| `supportsFavorites` | `true` | `true` | `true` | `true` | `true` | `true` |
| `supportsFavicons` | `false` (Stage 3 host fallback) | `false` (Stage 3 host fallback) | `false` | `true` (`icons.json`) | `true` (`icons.json`) | `true` (`iconUrl`) |
| `supportsSaveUrl` | `false` | `true` | `false` | `false` | `true` (`POST /v2/pages.json`) | `false` |

### 4.2 Normalized Document, Feed, Book & Error Models

```kotlin
package com.epod.reader.backends.model

@Serializable
enum class NormalizedArticleLocation { FEED, LATER, ARCHIVE }

@Serializable
enum class NormalizedBookShelf {
    WANT_TO_READ,
    CURRENTLY_READING,
    FINISHED,
    DID_NOT_FINISH,
}

data class NormalizedFeed(
    val feedId: String,
    val title: String,
    val homeUrl: String? = null,
    val iconUrl: String? = null,
)

data class NormalizedDocument(
    val remoteId: String,
    val tabSlot: TabSlot,
    val location: NormalizedArticleLocation,
    val title: String,
    val author: String = "",
    val sourceName: String = "",
    val summary: String = "",
    val wordCount: Int = 0,
    val readingMinutes: Int = 0,
    val coverUrl: String? = null,
    val sourceUrl: String? = null,
    val htmlContent: String? = null,
    val isFullTextContent: Boolean = false,
    val extractedContentUrl: String? = null,
    val isSeen: Boolean = false,
    val readingProgress: Float = 0f,
    val isFavorite: Boolean = false,
    val remoteUpdatedAtMs: Long = 0L,
    val addedAtMs: Long = 0L,
    val publishedAtMs: Long = 0L,
    val lastMovedAtMs: Long = 0L,
    val opaqueTagsJson: String = "[]",
    // Stage 3 favicon hooks (populated in Stages 1–2):
    val feedId: String? = null,
    val feedHomeUrl: String? = null,
    val sourceIconUrl: String? = null,
)

data class NormalizedBook(
    val remoteDocId: String,
    val remoteBookId: String? = null,
    val shelf: NormalizedBookShelf? = null,
    val location: NormalizedArticleLocation,
    val title: String,
    val author: String = "",
    val wordCount: Int = 0,
    val readingMinutes: Int = 0,
    val pageCount: Int = 0,
    val coverUrl: String? = null,
    val rawDownloadUrl: String? = null,
    val readingProgress: Float = 0f,
    val isFavorite: Boolean = false,
    val remoteUpdatedAtMs: Long = 0L,
    val addedAtMs: Long = 0L,
    val lastActivityAtMs: Long = 0L,
    val opaqueTagsJson: String = "[]",
)

data class BookSessionRecord(
    val remoteDocId: String,
    val remoteBookId: String?,
    val title: String,
    val author: String?,
    val startTimeIso: String,
    val endTimeIso: String,
    val durationSeconds: Int,
    val startProgress: Float,
    val endProgress: Float,
    val postToFeed: Boolean,
)

data class BackendSyncResult<T>(
    val items: List<T>,
    val deletedOrMovedOutRemoteIds: Set<String> = emptySet(),
    // Per-location authoritative/truncated sets replace a single boolean so Readwise 24h routine
    // fullSync can mark LATER authoritative while keeping ARCHIVE incremental (and FEED partial).
    val authoritativeLocations: Set<NormalizedArticleLocation> = emptySet(),
    val truncatedLocations: Set<NormalizedArticleLocation> = emptySet(),
    val isAuthoritativeBookSnapshot: Boolean = false,
    val isTruncatedBookSnapshot: Boolean = false,
    val nextHistoryCursor: String? = null,
    val historyInitialized: Boolean = false,
    val historyExhausted: Boolean = false,
    val updatedExtrasJson: String? = null,
    val syncWatermarkIsoOrMs: String? = null,
)

data class RemotePageBatch<T>(
    val items: List<T>,
    val nextCursor: String?,
    val reportedTotal: Int = 0,
)

data class SavedRemoteDoc(
    val remoteId: String,
    val canonicalUrl: String?,
    val document: NormalizedDocument? = null,
    val updatedExtrasJson: String? = null,
)

data class ExtractedArticleContent(
    val htmlContent: String,
    val title: String? = null,
    val author: String? = null,
    val sourceUrl: String? = null,
    val wordCount: Int? = null,
    val freshExtractedContentUrl: String? = null,
)

data class BulkMutationOutcome(
    val succeededRemoteIds: Set<String> = emptySet(),
    val permanentFailedRemoteIds: Set<String> = emptySet(),
    val transientFailedRemoteIds: Set<String> = emptySet(),
)

@Serializable
data class TabSyncState(
    val accountId: String,
    val lastSyncEpochMs: Long = 0L,
    val lastFullSyncEpochMs: Long = 0L,
    val lastSyncWatermark: String? = null,
    val historyCursor: String? = null,
    val historyPaginationInitialized: Boolean = false,
    val historyExhausted: Boolean = false,
    val oldestFeedCutoffMs: Long = 0L,
    val backfillCompleted: Boolean = false,
    val providerExtrasJson: String = "{}",
)

sealed class BackendException(
    val statusCode: Int?,
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    class Unauthorized(statusCode: Int = 401, message: String) : BackendException(statusCode, message)
    class RateLimited(val retryAfterMs: Long?, message: String) : BackendException(429, message)
    class Deleted(val remoteId: String, message: String) : BackendException(404, message)
    class Network(message: String, cause: Throwable? = null) : BackendException(null, message, cause)
    class PermanentProtocol(statusCode: Int, message: String) : BackendException(statusCode, message)
    class TransientServer(statusCode: Int, message: String) : BackendException(statusCode, message)
}
```

### 4.3 Backend Provider & Tab Interfaces (`:reader-backends`)

```kotlin
package com.epod.reader.backends.api

import com.epod.reader.backends.model.*
import java.io.File
import java.io.InputStream

data class RangeBytesResult(
    val statusCode: Int,
    val bytes: ByteArray,
    val totalLength: Long? = null,
)

/**
 * Domain-scoped HTTP asset fetcher. All methods throw [BackendException] on HTTP errors
 * (including [BackendException.Unauthorized] on 401/403 and [BackendException.PermanentProtocol]
 * on 400/404) so `EpubRemoteOpfSniffer` and `ContentDownloadManager` can inspect `statusCode`
 * (e.g., 400/403 S3 pre-signed URL expiry) and refresh via `BooksBackend.refreshBookDownloadUrl`.
 */
interface AssetDownloader {
    suspend fun fetchRawBytes(
        url: String,
        maxBytes: Int = 20 * 1024 * 1024,
        account: AccountRecord? = null,
        includeAccountAuthIfSameOrigin: Boolean = false,
    ): ByteArray

    suspend fun fetchRangeBytes(
        url: String,
        rangeHeader: String,
        maxBytes: Int = 2 * 1024 * 1024,
        account: AccountRecord? = null,
        includeAccountAuthIfSameOrigin: Boolean = false,
    ): RangeBytesResult?

    suspend fun <T> streamRemoteAsset(
        url: String,
        account: AccountRecord? = null,
        includeAccountAuthIfSameOrigin: Boolean = false,
        acceptHeader: String? = null,
        block: (InputStream) -> T,
    ): T

    suspend fun downloadToFile(
        url: String,
        destFile: File,
        resumePartFile: File = File(destFile.parentFile, "${destFile.name}.part"),
        maxBytes: Long = 256L * 1024L * 1024L,
        account: AccountRecord? = null,
        includeAccountAuthIfSameOrigin: Boolean = false,
        acceptHeader: String? = null,
    ): File
}

fun interface AccountCredentialsUpdater {
    suspend fun updateRefreshedCredentials(accountId: AccountId, newCredentials: AuthCredentials)
}

interface FeedBackend {
    val capabilities: BackendCapabilities

    suspend fun syncFeed(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        feedWindowCutoffMs: Long,
        syncCycleId: String? = null,
        sharedMinWatermark: String? = null,
        includeRawBookUrlsInDelta: Boolean = false,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
    ): BackendSyncResult<NormalizedDocument>

    suspend fun loadMoreFeedHistory(
        account: AccountRecord,
        syncState: TabSyncState,
        knownRemoteIds: Set<String>,
        localFeedCount: Int,
    ): RemotePageBatch<NormalizedDocument>

    suspend fun bulkSetSeen(
        account: AccountRecord,
        remoteIds: List<String>,
        seen: Boolean,
    ): BulkMutationOutcome

    suspend fun setFavorite(
        account: AccountRecord,
        remoteId: String,
        isFavorite: Boolean,
        knownOpaqueTagsJson: String = "[]",
    ): String? = null // returns updated opaqueTagsJson when applicable (e.g. Readwise)

    suspend fun updateProgress(
        account: AccountRecord,
        remoteId: String,
        progress: Float,
    ) = Unit

    suspend fun fetchArticleHtml(
        account: AccountRecord,
        remoteId: String,
    ): NormalizedDocument?

    suspend fun fetchFullArticleHtml(
        account: AccountRecord,
        remoteId: String,
        cachedExtractedUrl: String?,
    ): ExtractedArticleContent? = null
}

interface LaterBackend {
    val capabilities: BackendCapabilities

    suspend fun syncLaterAndArchive(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        includeHtmlContent: Boolean,
        syncCycleId: String? = null,
        sharedMinWatermark: String? = null,
        includeRawBookUrlsInDelta: Boolean = false,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
    ): BackendSyncResult<NormalizedDocument>

    suspend fun loadMoreArchive(
        account: AccountRecord,
        syncState: TabSyncState,
    ): RemotePageBatch<NormalizedDocument>

    suspend fun saveUrl(
        account: AccountRecord,
        url: String,
        syncState: TabSyncState?,
    ): SavedRemoteDoc

    suspend fun moveToLater(
        account: AccountRecord,
        remoteId: String,
        fromFeedInPlace: Boolean,
    )

    suspend fun archiveArticle(
        account: AccountRecord,
        remoteId: String,
    )

    suspend fun bulkSetSeen(
        account: AccountRecord,
        remoteIds: List<String>,
        seen: Boolean,
    ): BulkMutationOutcome = BulkMutationOutcome(succeededRemoteIds = remoteIds.toSet())

    suspend fun setFavorite(
        account: AccountRecord,
        remoteId: String,
        isFavorite: Boolean,
        knownOpaqueTagsJson: String = "[]",
    ): String? = null

    suspend fun updateProgress(
        account: AccountRecord,
        remoteId: String,
        progress: Float,
    ) = Unit

    suspend fun fetchArticleHtml(
        account: AccountRecord,
        remoteId: String,
    ): NormalizedDocument?

    suspend fun fetchFullArticleHtml(
        account: AccountRecord,
        remoteId: String,
        cachedExtractedUrl: String?,
    ): ExtractedArticleContent? = null
}

interface BooksBackend {
    val capabilities: BackendCapabilities

    suspend fun syncBooks(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        syncCycleId: String? = null,
        sharedMinWatermark: String? = null,
        includeRawBookUrlsInDelta: Boolean = true,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
    ): BackendSyncResult<NormalizedBook>

    suspend fun fetchBookMetadata(
        account: AccountRecord,
        remoteDocId: String,
    ): NormalizedBook?

    /**
     * Fetches a fresh download URL for [remoteDocId].
     * Contract: MUST throw [BackendException.Deleted] when the book no longer exists remotely;
     * returns `null` ONLY when the book exists remotely without a downloadable URL (mapped by
     * `ContentDownloadManager` to [BackendException.PermanentProtocol] 404 without purging the book).
     */
    suspend fun refreshBookDownloadUrl(
        account: AccountRecord,
        remoteDocId: String,
    ): String?

    /** Returns `remoteDocId -> rawDownloadUrl` for batch unscanned EPUB sniffing. */
    suspend fun preloadRawBookUrls(
        account: AccountRecord,
    ): Map<String, String> = emptyMap()

    suspend fun setBookStatus(
        account: AccountRecord,
        remoteDocId: String,
        remoteBookId: String?,
        title: String,
        author: String?,
        shelf: NormalizedBookShelf,
        targetProgress: Float?,
        finishedAtIso: String?,
    ): String? // returns resolved remoteBookId

    suspend fun updateBookProgress(
        account: AccountRecord,
        remoteDocId: String,
        progress: Float,
    )

    suspend fun setFavorite(
        account: AccountRecord,
        remoteDocId: String,
        isFavorite: Boolean,
        knownOpaqueTagsJson: String = "[]",
    ): String? = null

    suspend fun recordReadingSession(
        account: AccountRecord,
        session: BookSessionRecord,
    ): String? // returns resolved remoteBookId

    fun clearSessionCache(accountId: AccountId) = Unit
}

interface ReaderBackendProvider {
    val descriptor: BackendDescriptor

    suspend fun authenticate(input: AuthSubmission): AuthVerificationResult
    fun feedBackend(): FeedBackend? = null
    fun laterBackend(): LaterBackend? = null
    fun booksBackend(): BooksBackend? = null
}

sealed interface AuthSubmission {
    data class Token(val rawToken: String) : AuthSubmission
    data class Basic(val email: String, val password: String) : AuthSubmission
    data class GReader(
        val preset: GReaderPreset,
        val serverUrl: String,
        val username: String,
        val password: String,
    ) : AuthSubmission
}

sealed interface AuthVerificationResult {
    data class Success(
        val displayLabel: String,
        val serverHost: String?,
        val credentials: AuthCredentials,
    ) : AuthVerificationResult

    data class Failure(
        val message: String,
        val isUnauthorized: Boolean = false,
    ) : AuthVerificationResult
}

data class BackendHandle<T>(
    val account: AccountRecord,
    val backend: T,
)

interface BackendRegistry {
    fun allDescriptors(): List<BackendDescriptor>
    fun descriptorsForTab(tab: TabSlot): List<BackendDescriptor>
    fun providerFor(type: ProviderType): ReaderBackendProvider
}

class DefaultBackendRegistry(
    callFactory: okhttp3.Call.Factory,
    credentialsUpdater: AccountCredentialsUpdater,
    accountExtrasStore: com.epod.reader.backends.auth.AccountExtrasReader,
    deviceModel: String? = null,
    deviceVendor: String? = null,
    readwiseBaseUrl: String = "https://readwise.io",
    readwiseMcpUrl: String = "https://mcp2.readwise.io/mcp",
    feedbinBaseUrl: String = "https://api.feedbin.com",
) : BackendRegistry
// AppContainer constructs `DefaultBackendRegistry(...)` passing `AccountStore` (for both
// `AccountCredentialsUpdater` and `AccountExtrasReader`) and constructs `OkHttpAssetDownloader(callFactory, credentialsUpdater)`.
```

#### Exact `AccountStore`, `CredentialKeyValueStore`, `LegacyReadwiseMigrationSource` & `TabSyncStateStore` Contracts

```kotlin
package com.epod.reader.backends.auth

import com.epod.reader.backends.model.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

interface CredentialKeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
}

data class LegacyReadwiseMigrationData(
    val rawToken: String?,
    val sessionOwnerTokenHash: String?,
    val lastReaderSyncIso: String?,
    val lastFullSyncEpochMs: Long,
    val hasCompletedFeedBackfill: Boolean,
    val archiveNextPageCursor: String?,
    val archivePaginationInitialized: Boolean,
    val archiveHistoryExhausted: Boolean,
    val feedNextPageCursor: String?,
    val feedPaginationInitialized: Boolean,
    val feedHistoryExhausted: Boolean,
    val oldestLoadedFeedCutoffMs: Long,
)

interface LegacyReadwiseMigrationSource {
    fun readLegacyData(): LegacyReadwiseMigrationData
    fun writeMigratedTabSyncStates(statesByTab: Map<TabSlot, TabSyncState>)
    fun clearLegacyAuthAndPreferences()
}

interface TabSyncStateStore {
    fun get(tab: TabSlot): TabSyncState?
    fun save(tab: TabSlot, state: TabSyncState)
    fun clear(tab: TabSlot)
    fun clearAll()
}

interface AccountExtrasReader {
    fun getAccountExtrasJson(accountId: AccountId): String
    suspend fun setAccountExtrasJson(accountId: AccountId, extrasJson: String)
}

@Serializable
data class AccountStoreSnapshot(
    val version: Int = 1,
    val legacyMigrationDone: Boolean = false,
    val accounts: List<AccountRecord> = emptyList(),
    val tabBindings: Map<TabSlot, AccountId?> = emptyMap(),
    val accountExtras: Map<String, String> = emptyMap(), // accountId.value -> provider extras JSON (e.g. Feedbin pagesFeedId)
)

interface AccountStore : AccountExtrasReader {
    val accountsFlow: StateFlow<List<AccountRecord>>
    val tabBindingsFlow: StateFlow<Map<TabSlot, AccountId?>>

    fun bindingFor(tab: TabSlot): AccountId?
    fun accountFor(accountId: AccountId): AccountRecord?
    fun accountsForProvider(provider: ProviderType): List<AccountRecord>
    fun hasAnyConfiguredTab(): Boolean
    fun isLocalCleartextOriginAllowed(scheme: String, host: String, port: Int): Boolean

    suspend fun initializeAndMigrate(legacySource: LegacyReadwiseMigrationSource?)
    suspend fun upsertAndBindAccount(
        account: AccountRecord,
        bindToTab: TabSlot?,
    ): AccountRecord
    suspend fun bindTab(tab: TabSlot, accountId: AccountId)
    suspend fun unbindTab(tab: TabSlot)
    suspend fun removeAccount(accountId: AccountId): Set<TabSlot> // returns previously bound tabs
    suspend fun updateCredentials(accountId: AccountId, newCredentials: AuthCredentials)
    suspend fun markNeedsReauth(accountId: AccountId, needsReauth: Boolean)
}
```

#### Concrete `OkHttpAssetDownloader` Same-Origin Auth Contract

- Lives in `com.epod.reader.backends.api` (`internal` HTTP execution helpers, `public` constructor taking `callFactory: Call.Factory` and optional `greaderCredentialsUpdater: AccountCredentialsUpdater?` for Stage 3 same-origin GReader icons).
- When `includeAccountAuthIfSameOrigin == true` and `account != null`:
  - Computes `baseOrigin` from `account.credentials`: `ReadwiseToken -> https://readwise.io:443`, `FeedbinBasic -> https://api.feedbin.com:443`, `GReaderAuth -> originOf(serverBaseUrl)`.
  - Attaches `Authorization` header **ONLY** when `url` matches `baseOrigin` (`scheme == base.scheme && host.equals(base.host, ignoreCase = true) && port == base.port`) — never on redirects/CDNs/S3.
  - Formats auth header per provider (`Token <t>`, `Basic <b64>`, `GoogleLogin auth=<t>`).
- Translates all non-2xx HTTP responses into `BackendException` (`401` → `Unauthorized`, `429` → `RateLimited`, `404` → `Deleted`/`PermanentProtocol(404)`, `400`/`403`/other `4xx` → `PermanentProtocol(code)`, `5xx` → `TransientServer(code)`, `IOException` → `Network`). Note `EpubRemoteOpfSniffer` and `ContentDownloadManager` catch `BackendException` and check `statusCode == 400 || statusCode == 403` to refresh expired S3 `raw_source_url` 1x via `BooksBackend.refreshBookDownloadUrl`.

### 4.4 Rock-Solid `localId` Strategy & Collision Prevention

**Chosen Strategy: Legacy Readwise Bare-ID Preservation + Account-Namespaced IDs for All New Accounts**

1. **Legacy upgraded Readwise account** (`accountId = AccountId("readwise_legacy")`, `useBareLocalIds = true`):
   - `buildLocalDocId(account, remoteId)` returns **`remoteId` verbatim** (e.g., `"01jc9..."`).
   - `buildSaveUrlOutboxDocId(accountId, normalizedUrl)` uses `"save_url:${sha256Hex(normalizedUrl)}"` when `accountId.value == "readwise_legacy"` and `"save_url:${accountId.value}:${sha256Hex(normalizedUrl)}"` otherwise.
   - **Why**: Existing v7 state uses `doc.id` as the key across **7 independent places** (`reader_documents.id`, `sync_outbox.docId`, `articles/<SafeKey(id)>.html`, `article_images/<SafeKey(id)>/`, `books/<SafeKey(id)>.epub`, `covers/<SafeKey(id)>.v2.png`, `cache/epub_assets/<SafeKey(id)>/`, `AppPreferences.lastReadBookId`, and `persistedBookSessionJson.docId`). Preserving bare IDs for `readwise_legacy` guarantees **zero file moves, zero JSON rewrites, zero orphan cover pruning, and zero lost progress/sessions** during v7→v8 migration.

2. **Every newly signed-in account** (new Readwise sign-in, any Feedbin account, any GReader account):
   - Generated `AccountId` = `"${provider.id}_${8-char random/unique hex}"` (e.g., `"feedbin_9a3c1f02"`, `"greader_4b12e890"`, `"readwise_7f001122"`).
   - `useBareLocalIds = false`.
   - `buildLocalDocId(account, remoteId)` = `"${account.id.value}:$remoteId"`.
   - **Why collisions are mathematically impossible**:
     - Every new `localId` contains `:` prefixed by `<provider>_<hex>:`. Readwise legacy ULIDs (`01jc...`) and legacy `save_url:<sha256>` never start with `<provider>_<hex>:`.
     - Two different accounts always have distinct `accountId` prefixes, so Feedbin entry `"12345"` (`feedbin_9a3c1f02:12345`) never collides with another Feedbin account (`feedbin_11223344:12345`) or GReader or Readwise.
     - Within the same Readwise account bound to both `FEED` and `LATER`, a document moved in-place from `FEED` to `LATER` keeps the exact same `localId`, transitioning its `tabSlot` cleanly from `FEED` to `LATER` without duplicate rows.
     - Within the same Feedbin account bound to both `FEED` and `LATER`, RSS feed entry IDs and Pages feed entry IDs are disjoint Feedbin entry IDs on the server (and `Feed` excludes `pagesFeedId` while `Later` accepts only `pagesFeedId`), so they never overlap across tabs.

3. **`SafeKey` Safety for GReader & Feedbin IDs**:
   - `SafeKey.kt` (`core-eink/src/main/kotlin/com/epod/eink/storage/SafeKey.kt`) preserves stems matching `^[A-Za-z0-9_-]{1,128}$` and hashes everything else to `"id_<64-char sha256>"` with canonical parent containment checks.
   - Because new `localId` values contain `:` (and GReader canonical IDs contain `tag:google.com,2005:reader/item/...` with `:`, `,`, `/`), `SafeKey.toSafeFileStem(localId)` **always** maps them to a fixed 67-char `"id_<sha256>"` file/directory stem across `articles/`, `article_images/`, `books/`, `covers/`, and `cache/epub_assets/`. No path traversal or filename-length overflow is possible.

### 4.5 Room Database v7 → v8 Schema & Migration

**CRITICAL Android API 28 (`minSdk = 28`) Constraint**: Android 9 ships SQLite 3.22, which does **not** support `ALTER TABLE ... RENAME COLUMN`. Therefore `MIGRATION_7_8` must strictly use `ALTER TABLE ... ADD COLUMN ...`, `UPDATE`, and `CREATE INDEX` — keeping the SQLite column name `readwiseBookId` while aliasing it in Kotlin as `@ColumnInfo(name = "readwiseBookId") val remoteBookId: String? = null`.

#### Updated Entities (`ReaderDatabase.kt`, `version = 8`)

```kotlin
@Entity(
    tableName = "reader_documents",
    indices = [
        Index(value = ["tabSlot", "kind", "location", "sortTimestampMs"]),
        Index(value = ["tabSlot", "kind", "location", "feedPublishedAtMs", "id"]),
        Index(value = ["tabSlot", "accountId"]),
        Index(value = ["readwiseBookId"]),
        Index(value = ["accountId", "remoteId"]),
    ],
)
data class ReaderDocumentEntity(
    @PrimaryKey val id: String,
    val tabSlot: String = "LATER",          // "FEED" | "LATER" | "BOOKS"
    val providerId: String = "readwise",    // ProviderType.id
    val accountId: String = "readwise_legacy",
    val remoteId: String = id,
    val kind: String,
    val location: String,
    @ColumnInfo(name = "readwiseBookId")
    val remoteBookId: String? = null,
    val shelf: String? = null,
    val title: String,
    val author: String = "",
    val sourceName: String = "",
    val summary: String = "",
    val wordCount: Int = 0,
    val readingMinutes: Int = 0,
    val pageCount: Int = 0,
    val charCount: Int = 0,
    val coverUrl: String? = null,
    val localCoverPath: String? = null,
    val localContentPath: String? = null,
    val isDownloaded: Boolean = false,
    val isSeen: Boolean = false,
    val readingProgress: Float = 0f,
    val lastReadAtMs: Long = 0L,
    val remoteUpdatedAtMs: Long = 0L,
    val addedAtMs: Long = 0L,
    val feedPublishedAtMs: Long = 0L,
    val sortTimestampMs: Long = 0L,
    val sourceUrl: String? = null,
    val isFavorite: Boolean = false,
    val tagsJson: String = "[]",
    val seriesName: String = "",
    val seriesIndex: Float? = null,
    val seriesMetadataScanned: Boolean = false,
    // Stage 2 full-text hooks:
    val isFullTextFetched: Boolean = true,
    val extractedContentUrl: String? = null,
    // Stage 3 favicon hooks:
    val feedId: String? = null,
    val feedHomeUrl: String? = null,
    val sourceIconUrl: String? = null,
)
```

```kotlin
@Entity(
    tableName = "sync_outbox",
    indices = [
        Index(value = ["tabSlot", "createdAtMs"]),
        Index(value = ["docId"]),
        Index(value = ["createdAtMs"]),
    ],
)
data class OutboxMutationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val tabSlot: String = "LATER",
    val accountId: String = "readwise_legacy",
    val docId: String,
    val mutationType: String,
    val payloadJson: String,
    val createdAtMs: Long,
    val attemptCount: Int = 0,
)
```

#### Exact `MIGRATION_7_8` SQL

```kotlin
val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE reader_documents ADD COLUMN tabSlot TEXT NOT NULL DEFAULT 'LATER'")
        db.execSQL("ALTER TABLE reader_documents ADD COLUMN providerId TEXT NOT NULL DEFAULT 'readwise'")
        db.execSQL("ALTER TABLE reader_documents ADD COLUMN accountId TEXT NOT NULL DEFAULT 'readwise_legacy'")
        db.execSQL("ALTER TABLE reader_documents ADD COLUMN remoteId TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE reader_documents ADD COLUMN isFullTextFetched INTEGER NOT NULL DEFAULT 1")
        db.execSQL("ALTER TABLE reader_documents ADD COLUMN extractedContentUrl TEXT")
        db.execSQL("ALTER TABLE reader_documents ADD COLUMN feedId TEXT")
        db.execSQL("ALTER TABLE reader_documents ADD COLUMN feedHomeUrl TEXT")
        db.execSQL("ALTER TABLE reader_documents ADD COLUMN sourceIconUrl TEXT")

        db.execSQL(
            """
            UPDATE reader_documents
            SET tabSlot = CASE
                WHEN kind = 'BOOK' THEN 'BOOKS'
                WHEN location = 'feed' THEN 'FEED'
                ELSE 'LATER'
            END,
            remoteId = id
            """.trimIndent(),
        )

        db.execSQL("DROP INDEX IF EXISTS index_reader_documents_kind_location_sortTimestampMs")
        db.execSQL("DROP INDEX IF EXISTS index_reader_documents_kind_location_feedPublishedAtMs_id")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_reader_documents_tabSlot_kind_location_sortTimestampMs " +
                "ON reader_documents(tabSlot, kind, location, sortTimestampMs)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_reader_documents_tabSlot_kind_location_feedPublishedAtMs_id " +
                "ON reader_documents(tabSlot, kind, location, feedPublishedAtMs, id)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_reader_documents_tabSlot_accountId " +
                "ON reader_documents(tabSlot, accountId)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_reader_documents_accountId_remoteId " +
                "ON reader_documents(accountId, remoteId)",
        )

        db.execSQL("ALTER TABLE sync_outbox ADD COLUMN tabSlot TEXT NOT NULL DEFAULT 'LATER'")
        db.execSQL("ALTER TABLE sync_outbox ADD COLUMN accountId TEXT NOT NULL DEFAULT 'readwise_legacy'")
        db.execSQL(
            """
            UPDATE sync_outbox
            SET tabSlot = COALESCE(
                (SELECT d.tabSlot FROM reader_documents d WHERE d.id = sync_outbox.docId LIMIT 1),
                CASE mutationType
                    WHEN 'MARK_SEEN' THEN 'FEED'
                    WHEN 'MARK_UNSEEN' THEN 'FEED'
                    WHEN 'FINISH_BOOK' THEN 'BOOKS'
                    WHEN 'RESTART_BOOK' THEN 'BOOKS'
                    WHEN 'SET_BOOK_STATUS' THEN 'BOOKS'
                    WHEN 'CREATE_BOOK_SESSION' THEN 'BOOKS'
                    WHEN 'MOVE_TO_LATER' THEN 'LATER'
                    WHEN 'ARCHIVE_ARTICLE' THEN 'LATER'
                    WHEN 'SAVE_URL_TO_LATER' THEN 'LATER'
                    ELSE 'LATER'
                END
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_sync_outbox_tabSlot_createdAtMs " +
                "ON sync_outbox(tabSlot, createdAtMs)",
        )
    }
}
```

#### Key DAO Scoping Updates (`ReaderDocumentDao` & `OutboxDao`)

- `observeFeedArticles()` → `WHERE tabSlot = 'FEED' AND kind = 'ARTICLE' AND location = 'feed' ORDER BY feedPublishedAtMs ASC, id ASC`
- `observeArticles(location)` → `WHERE tabSlot = 'LATER' AND kind = 'ARTICLE' AND location = :location ORDER BY sortTimestampMs DESC, id ASC`
- `observeBooks()` → `WHERE tabSlot = 'BOOKS' AND kind = 'BOOK' ORDER BY sortTimestampMs DESC, id ASC`
- Add tab-scoped queries & delete helpers (never leave global `deleteByIds` / `getPendingAutoDownloadCandidates` unscoped for tab sync!):
  - `getByTab(tabSlot: String): List<ReaderDocumentEntity>`
  - `getByIds(ids: List<String>): List<ReaderDocumentEntity>` *(used by `CatalogReconciler` when `FEED` sync runs so rows already moved locally to `tabSlot = 'LATER'` aren't overwritten back into `FEED`)*
  - `getIdsByTab(tabSlot: String): List<String>`
  - `getAllBookIds(): List<String>` (scoped to `WHERE tabSlot = 'BOOKS' AND kind = 'BOOK'`)
  - `getUnscannedBookCandidates(): List<ReaderDocumentEntity>` (scoped to `WHERE tabSlot = 'BOOKS' AND kind = 'BOOK' AND seriesMetadataScanned = 0`)
  - `getPendingAutoDownloadCandidatesForTab(tabSlot: String): List<ReaderDocumentEntity>` (note: `FEED` inline RSS HTML is saved eagerly during sync; auto-download covers `LATER` articles + `BOOKS` covers/active EPUBs)
  - `deleteByIdsForTab(tabSlot: String, ids: List<String>)` (`WHERE tabSlot = :tabSlot AND id IN (:ids)`)
  - `deleteByTab(tabSlot: String)`
  - `deleteOrphanedAccountRows(validAccountIds: Set<String>)` (used by `ensureIntegrity()` so newly configured accounts are never touched when pruning orphaned legacy rows)
  - `updateFullTextState(id: String, isFullTextFetched: Boolean, isDownloaded: Boolean, localContentPath: String?, charCount: Int, wordCount: Int, readingMinutes: Int, title: String?, author: String?, sourceUrl: String?)`
- `OutboxDao`:
  - `getOrderedForTab(tabSlot: String): List<OutboxMutationEntity>`
  - `getByDocIds(docIds: List<String>): List<OutboxMutationEntity>` *(used by `CatalogReconciler` when `FEED` sync runs to preserve docs with un-flushed cross-tab `MOVE_TO_LATER` in `LATER`)*
  - `countByTab(): List<TabOutboxCount>` (`SELECT tabSlot, COUNT(*) AS count FROM sync_outbox GROUP BY tabSlot`)
  - `deleteByDocsAndTypesForTab(tabSlot: String, docIds: List<String>, types: List<String>)`
  - `deleteByTab(tabSlot: String)`
  - `deleteOrphanedAccountMutations(validAccountIds: Set<String>)`

---

## 5. Multi-Account Auth, Per-Tab Onboarding & Settings `Accounts` Subpage

### 5.1 Encrypted `AccountStore` & One-Time Legacy Migration

1. **Storage Implementation**:
   - In `:app`: `AndroidCredentialKeyValueStore(context: Context)` wraps `EncryptedSharedPreferencesFactory.openOrFallback(context = appContext, prefsFileName = "epod_reader_accounts_encrypted", legacyPlaintextPrefsFileName = "epod_reader_accounts_private")`.
   - Never writes credentials to plaintext `SharedPreferences`. Keystore corruption automatically recovers via delete+recreate or `EphemeralMemorySharedPreferences` fallback.
   - In `:reader-backends`: `DefaultAccountStore` persists a single serialized JSON envelope `AccountStoreSnapshot(version = 1, legacyMigrationDone: Boolean, accounts: List<AccountRecord>, tabBindings: Map<TabSlot, AccountId?>)` under key `"accounts_snapshot_v1"`.
2. **One-Time Legacy v7 Readwise Migration**:
   - Executed atomically on `DefaultAccountStore` initialization (called inside `AppContainer.prewarmAsync()` on `Dispatchers.IO`, never on Main thread) when `snapshot.legacyMigrationDone == false`:
     1. Read legacy prefs `"epod_reader_auth_encrypted"` key `"readwise_access_token"` via `LegacyReadwiseMigrationSource` (sanitizing `"Token "` / `"Bearer "` prefixes via `TokenStorage.sanitizeToken` logic).
     2. Read all 12 legacy `AppPreferences` Readwise fields (`sessionOwnerTokenHash`, `lastReaderSyncIso`, `lastFullSyncEpochMs`, `hasCompletedFeedBackfill`, `hasCompletedTagsBackfill`, `archiveNextPageCursor`, `archivePaginationInitialized`, `archiveHistoryExhausted`, `feedNextPageCursor`, `feedPaginationInitialized`, `feedHistoryExhausted`, `oldestLoadedFeedCutoffMs`).
     3. Verify `tokenHash = sha256Hex(token)` vs `sessionOwnerTokenHash` (preserving existing v7 security check: if `sessionOwnerTokenHash != null && tokenHash != sessionOwnerTokenHash`, treat cached DB/files as belonging to a different token and mark residual wipe needed!).
     4. If valid legacy token exists:
        - Create `AccountRecord(id = AccountId("readwise_legacy"), provider = ProviderType.READWISE, displayLabel = maskToken(token), serverHost = "readwise.io", credentials = AuthCredentials.ReadwiseToken(token = token, tokenSha256 = tokenHash), needsReauth = false, useBareLocalIds = true)`.
          *(Also extend `AuthCredentials.ReadwiseToken` in `:backends` with `val tokenSha256: String` so both migrated and newly logged-in Readwise accounts preserve their token hash for re-auth verification.)*
        - Bind **all 3 tabs** (`FEED`, `LATER`, `BOOKS`) to `AccountId("readwise_legacy")`.
        - Populate per-tab `TabSyncState` via `TabSyncStateStore` (`get(tab: TabSlot)`, `save(tab: TabSlot, state: TabSyncState)`, `clear(tab: TabSlot)`, `clearAll()` — implemented directly by `AppPreferences` on top of `"epod_reader_preferences"` using `"tab_sync_state_${tab.name}"` keys, cleared cleanly per-tab on `disconnectTab(tab)` or tab account switch):
          - `FEED` gets `feedNextPageCursor`, `feedPaginationInitialized`, `feedHistoryExhausted`, `oldestLoadedFeedCutoffMs`, `hasCompletedFeedBackfill`.
          - `LATER` gets `archiveNextPageCursor`, `archivePaginationInitialized`, `archiveHistoryExhausted`, `lastReaderSyncIso`.
          - `BOOKS` gets `lastReaderSyncIso`, `lastFullSyncEpochMs`.
          - `hasCompletedTagsBackfill` is retired (multi-backend sync no longer runs a standalone Readwise tags backfill) and is **explicitly cleared** rather than copied into `TabSyncState`.
        - Clear legacy key `"readwise_access_token"` from `"epod_reader_auth_encrypted"` and remove all 12 legacy flat keys (`sessionOwnerTokenHash` + the 11 sync/backfill/cursor keys including `hasCompletedTagsBackfill`) from `"epod_reader_preferences"` **after** committing `legacyMigrationDone = true`.
     5. If no legacy token exists:
        - Persist `legacyMigrationDone = true`, `accounts = emptyList()`, `tabBindings = emptyMap()` (`FEED/LATER/BOOKS -> null`).
        - `SyncCoordinator.ensureIntegrity()` runs **inside `prewarmAsync()` BEFORE setting `_isCoreReadyFlow.value = true`** and cleans up ONLY orphaned v7 rows/outbox/files whose `accountId` does not exist in `AccountStoreSnapshot` (`deleteOrphanedAccountRows`), never wiping unrelated or newly added accounts.
   - **Result**: Existing Readwise users upgrade to v8 with zero login prompt, zero re-sync, all downloaded articles/EPUBs/covers intact, all queued outbox items preserved, and `persistedBookSessionJson` / `lastReadBookId` intact.

### 5.2 Navigation Graph (`AppRoute`) & Removal of `LoginScreen`

- **Delete**: `reader/app/src/main/kotlin/com/epod/reader/ui/screens/LoginScreen.kt` and `AppRoute.Login` + `LoginUiState`.
- **New `AppRoute`**:
  ```kotlin
  sealed interface AppRoute {
      data object Home : AppRoute
      data class Reader(val docId: String) : AppRoute
      data class Toc(val docId: String) : AppRoute
      data object Settings : AppRoute
      data object Accounts : AppRoute
      data class ConnectSource(
          val provider: ProviderType,
          val targetTab: TabSlot? = null, // null when adding standalone from AccountsScreen
          val reauthAccountId: AccountId? = null,
          val returnToAccounts: Boolean = false,
      ) : AppRoute
      data object UiFontPicker : AppRoute
      data object DevSettings : AppRoute
  }
  ```
- **Startup Route**: Always `AppRoute.Home` on `selectedHomeTabFlow.value` (defaults to `HomeTab.FEED`). Zero startup blocking login gate.
- **`BackHandler` in `MainActivity.kt`**: Enabled whenever `state.route != AppRoute.Home`.
  - `ConnectSource` back returns to `Accounts` when `returnToAccounts == true` (including `Accounts -> Connect`), else `Home`.
  - `Accounts` back returns to `Settings`.

### 5.3 Per-Tab Unconfigured Onboarding & Home Chrome Rules

When `state.tabBindings[selectedTab.toTabSlot()] == null`:

1. **Top Bar (`EInkTopBar`)**:
   - `leftContent`: Hide `Unseen/Seen` (`FEED`), `Later/Archive` (`LATER`), and `Shelf (N) ▾` / `Series` (`BOOKS`). Show static `BasicText` header title (`"Feed"`, `"Later"`, or `"Books"`) in `EInkTypography.headerTitle`.
   - `rightContent`: Hide `SortArrowsGlyph`, page-number pill (`"1 / N"`), and Non-E-Ink unread counter pill. Keep `SettingsGearGlyph` visible and clickable!
2. **Pull-to-Refresh, Continue Reading & Hardware Volume Keys**:
   - Disable `eInkVerticalSwipe` / `onPullToRefresh` on unconfigured tabs.
   - Hide `HomeContinueReadingBar` on unconfigured `BOOKS` tab.
   - **Hardware Volume-Key Paging (`onVolumeUpPressed` / `onVolumeDownPressed`)**: When the active `HomeTab` is unconfigured (`selectedAccountId(activeTab) == null`), `ReaderViewModel.onVolumeUpPressed` and `onVolumeDownPressed` must **no-op immediately** (do not page `UnconfiguredTabOnboarding`, trigger empty pagination, or show an error toast).
   - **Always preserve `HomeBottomTabBar`** (`Feed` | `Later` | `Books`) so the user can jump freely between tabs.
3. **Unconfigured Tab Body (`UnconfiguredTabOnboarding`)**:
   - Centered inside `Box(Modifier.fillMaxSize())` (with `verticalScroll(rememberScrollState())`, `widthIn(max = 600.dp)`, `rememberResponsiveScreenPadding(...)` so `320 × 533 dp` fits even with large fontScale):
   - Heading: e.g. `"Connect a Feed Source"`, `"Connect a Later Source"`, or `"Connect a Books Source"`.
   - Short 1-line subtitle: e.g. `"Choose a service for your Feed tab."`
   - Action buttons (only providers supporting this `TabSlot`):
     - For each `ProviderType` supporting `tabSlot`:
       - Existing healthy accounts (`provider == type && !needsReauth`):
         - Render `"Use ${provider.displayName}"` (`filled = true` if sole option or primary, or `"Use ${provider.displayName} (${account.displayLabel})"` if multiple accounts of same provider exist) → tapping immediately binds `accountStore.bindTab(tabSlot, account.id)` and runs `syncTab(tabSlot)` with zero extra login!
       - Existing expired account (`provider == type && needsReauth`):
         - Render `"Re-sign in to ${provider.displayName}"` → opens `AppRoute.ConnectSource(provider, tabSlot, reauthAccountId = account.id)`.
       - If no healthy account exists for `provider`:
         - Render `"Login to ${provider.displayName}"` (`filled = false`) → opens `AppRoute.ConnectSource(provider, tabSlot)`. *(Note: adding a second/separate account for an already signed-in provider is available from `AccountsScreen` `"Connect"` picker via `"Login to another ${provider.displayName} account"`.)*

4. **Configured Tab Error / Re-Auth Surface & Provider-Neutral Sync Strings (`HomeScreen.kt` & `HomeArticleRows.kt`)**:
   - Today `HomeScreen.kt` (`lines 682–694, 818–830, 894–912`) ONLY displays `syncError` inside `emptyMessage` when the active tab list is empty. When cached DB items/files remain on `401` (`needsReauth`) or offline sync failures, `HomeScreen` MUST render an inline bordered error/re-auth banner above the list/grid (`colors.danger` border + 1-line message + `"Re-sign in"` `EInkButton` when `tabStatus.needsReauth`, opening `AppRoute.ConnectSource(account.provider, activeTab, reauthAccountId = account.id, returnToAccounts = false)`).
   - Replace hardcoded Readwise strings in `HomeScreen.kt` (`"Syncing Readwise feed…"`, `"Syncing Readwise books…"`) and `HomeArticleRows.kt` (`"Syncing with Readwise…"`) with provider-neutral or active-provider labels (e.g., `"Syncing ${provider.displayName} feed…"` / `"Syncing…"`).

### 5.4 `ConnectSourceScreen` (`AppRoute.ConnectSource`)

Replaces `LoginScreen.kt` as a generic, Kompakt-tuned credential entry screen (`EInkTopBar` with `EInkBackButton("Connect ${provider.displayName}")` + scrollable form inside `imePadding()`):

- **Readwise (`AuthSpec.TokenAuth`)**:
  - `ACCESS TOKEN` `EInkTextField` (`KeyboardType.Ascii`, `ImeAction.Done`) + `"Paste"` `EInkButton` (`48.dp`) using `LocalClipboardManager`.
  - Helper text: `"Get your token at readwise.io/access_token"`.
- **Feedbin (`AuthSpec.BasicAuth`)**:
  - `EMAIL` `EInkTextField` (`KeyboardType.Email`, `EInkAutofillType.EmailAddress`, `ImeAction.Next`).
  - `PASSWORD` `EInkTextField` inside a `Row` with a `"Show"` / `"Hide"` `EInkButton` (`minHeight = 48.dp`, `minWidth = 64.dp`, matching `podcasts/.../LoginScreen.kt`!): `EInkTextField` wraps `TextFieldState`-based `BasicTextField` (`EInkTextField.kt`), which uses `outputTransformation = if (passwordVisible) null else OutputTransformation { for (i in 0 until length) replace(i, i + 1, "\u2022") }` — **do NOT use `VisualTransformation`/`PasswordVisualTransformation`**, and note `isPassword = !passwordVisible` only attaches accessibility semantics. Include `EInkAutofillType.Password`, `KeyboardType.Password`, `ImeAction.Done`.
  - Helper text: `"Authenticates via HTTPS with api.feedbin.com"`.
- **Google Reader (`AuthSpec.GReaderLogin`)**:
  - `SERVICE` `EInkSelectButton` / `EInkPickerHost` picker: `FreshRSS`, `BazQux`, `Miniflux`, `The Old Reader`, `Custom Server`.
  - `SERVER URL` `EInkTextField` (`KeyboardType.Uri`, `ImeAction.Next`) — shown & editable for `FreshRSS`, `Miniflux`, `Custom Server`; hidden or read-only summary for fixed presets (`BazQux`, `The Old Reader`). Includes `"Paste"` helper or autofill.
  - `USERNAME` `EInkTextField` (`KeyboardType.Email`, `EInkAutofillType.Username`, `ImeAction.Next`).
  - `API PASSWORD` `EInkTextField` with the same `OutputTransformation` `\u2022` masking + `"Show"` / `"Hide"` `EInkButton` (`KeyboardType.Password`, `EInkAutofillType.Password`, `ImeAction.Done`).
  - Helper text: dynamic per preset (e.g., FreshRSS: `"Enter base URL (auto-adds /api/greader.php) and API password"`).
- **Re-auth mode (`reauthAccountId != null`)**:
  - Pre-fills **locked / read-only** identity fields (`preset`, `serverUrl`, `email`, `username`) from the existing `AccountRecord` (only password/token starts blank) so a user re-authenticating cannot silently fuse Account A's cached documents, reading progress, and pending `sync_outbox` mutations onto Account B!
  - For Readwise token re-auth (which has no separate username), compare `sha256Hex(sanitizedNewToken)` against `existing.credentials.tokenSha256` (`tokenSha256` is always populated on login and legacy migration):
    - If `tokenSha256.isEmpty() || newTokenSha256 == existing.credentials.tokenSha256`: complete re-auth in place immediately (`updateAccountCredentials(reauthAccountId, newCredentials, clearNeedsReauth = true)`).
    - If `newTokenSha256 != existing.credentials.tokenSha256`: **pause before saving** and show an explicit 2-button inline confirmation prompt (`"Different Readwise token detected. Did you rotate the token for ${existing.displayLabel}, or sign in to a different Readwise account?"`):
      1. **`"Same Account (Rotated Token)"`** → updates `reauthAccountId` credentials + `tokenSha256` + `displayLabel` in place, keeping existing offline documents, progress, and pending outbox items intact.
      2. **`"Different Account (Start Fresh)"`** → creates a **new** `AccountRecord` (`createAccount` + `bindTab(targetTab, newAccount.id)`) leaving the old expired account's cached docs and outbox isolated under `reauthAccountId` (user can sign out / disconnect the old account later from `AccountsScreen` with no cross-account data poisoning!).
  - On verify success: updates `credentials` in place (`needsReauth = false`) on the existing `AccountId`, preserves all local DB rows/files/outbox, and retries flush + sync for all bound tabs!
- **New account mode**:
  - On verify success: creates `AccountRecord` (or reuses matching account if same `(provider, host, username/tokenHash)` already signed in!), binds `targetTab` (if non-null), navigates back to `Accounts` if `returnToAccounts` else `Home`, and starts `syncTab(targetTab)`.
- **Error slot**: Fixed-height bordered box with `colors.danger` (`maxLines = 3`, `TextOverflow.Ellipsis`), cleared on input change.

### 5.5 `:core-eink` `EInkSettingsScaffold.kt` Extension & Reader `SettingsScreen.kt`

1. **`core-eink/.../EInkSettingsScaffold.kt` (100% Backwards-Compatible for `podcasts/`)**:
   - Currently `onSignOut: () -> Unit` sits at parameter index 21 (before `modifier`, `wifiOnlyDownloads`, ..., `appliedHorizontalCutoutDp`), and `appSpecificSections: (@Composable ColumnScope.() -> Unit)? = null` is the **final** trailing-lambda parameter (line 177).
   - Give `onSignOut` a default in place (`onSignOut: () -> Unit = {}`), and insert the new optional parameters **immediately before `appSpecificSections`** (after `appliedHorizontalCutoutDp`) so every existing positional call in `podcasts/` and trailing-lambda `appSpecificSections` call stays 100% source-compatible:
     ```kotlin
     appliedHorizontalCutoutDp: Dp = 0.dp,
     onOpenAccounts: (() -> Unit)? = null,
     accountsButtonLabel: String = "Accounts",
     appSpecificSections: (@Composable ColumnScope.() -> Unit)? = null,
     ```
   - When `onOpenAccounts != null`:
     - Replace the `"ACCOUNT"` / `"Sign Out"` inline confirmation block with an `"ACCOUNTS"` section (`EInkSettingSection(title = "ACCOUNTS", labelGap = labelGap)`) showing optional `accountSubtitle` (if non-blank) + full-width `EInkButton(text = accountsButtonLabel, trailingIcon = ChevronGlyph(...))` calling `onOpenAccounts`.
   - When `onOpenAccounts == null` (`podcasts/`):
     - Renders the exact existing `"ACCOUNT"` + `accountSubtitle` + `"Sign Out"` + inline `"Sign Out?" Yes/No` block with zero visual or behavioral change.
2. **`reader/.../SettingsScreen.kt` & Session Gating**:
   - Pass `onOpenAccounts = viewModel::openAccounts`, `accountsButtonLabel = state.accountsButtonLabel` (e.g., `"Accounts"` or compact 1-line `"Accounts (N)"`), and **`accountSubtitle = null`**! Keeping `accountSubtitle = null` preserves the tight `406dp <= 413f` single-screen 3-button-nav Kompakt height budget verified in `ReaderViewModelTest.settingsVerticalRhythm_capsSpacingOnLargeScreensAndFits480x800SingleScreen` (adding a wrapped subtitle line would push height to `~430dp > 413f` and trigger scroll overflow on Kompakt).
   - Keep `READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP = 310f` and `READER_SETTINGS_GAP_COUNT = 10` exported alongside pure helpers:
     ```kotlin
     internal fun computeReaderSettingsEstimatedContentHeightDp(showPostToFeed: Boolean): Float =
         if (showPostToFeed) READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP else 274f

     internal fun computeReaderSettingsGapCount(showPostToFeed: Boolean): Int =
         if (showPostToFeed) READER_SETTINGS_GAP_COUNT else 9
     ```
   - Gate `POST TO FEED` on `showPostToFeed = state.booksCapabilities.supportsReadingSessions` (pass `appSpecificSections = if (showPostToFeed) { { EInkSwitchSettingRow("POST TO FEED", ...) } } else null`), passing `computeReaderSettingsEstimatedContentHeightDp(showPostToFeed)` / `computeReaderSettingsGapCount(showPostToFeed)` into `EInkSettingsScaffold` (and test both branches in `ReaderViewModelTest`).
   - Also gate `ReaderSessionController.onBookOpened` / `closeDocumentSessionAndFlush` and `SyncCoordinator.recordCompletedSession` on `booksCapabilities.supportsReadingSessions` so reading-session telemetry never queues `CREATE_BOOK_SESSION` outbox items when a non-Readwise Books backend is active.
   - Keep zero `EInkDivider`s in `reader/.../SettingsScreen.kt`.

### 5.6 `AccountsScreen` (`AppRoute.Accounts`)

- Wrapped in `EInkPickerHost` (for inline tab source selection on `"Connect"`).
- **Top Bar**: `EInkBackButton("Accounts", onClick = onBack)`.
- **Section 1 — `TABS`**:
  - Rows for `Feed`, `Later`, `Books`:
    - Displays tab label, bound provider + `account.displayLabel` (or `"Not connected"`), and `"Expired — re-sign in"` in `colors.danger` when `needsReauth`.
    - Bound tab shows `"Disconnect"` (`EInkButtonTone.DESTRUCTIVE`, `minHeight = 32.dp`).
    - Tapping `"Disconnect"` reveals inline confirmation:
      - Label: `"Disconnect ${tab.label}?"` (if `pendingOutboxCount[tab] > 0`: `"Disconnect ${tab.label}? ${count} unsynced item(s) will be discarded."`)
      - `"Yes"` (`filled = true`, `tone = EInkButtonTone.DESTRUCTIVE`) + `"No"` (`filled = false`).
    - Unbound tab shows `"Connect"` (`minHeight = 32.dp`) → opens `EInkActivePicker` listing:
      - `"Use ${provider.displayName} (${account.displayLabel})"` for every healthy signed-in eligible account,
      - `"Re-sign in to ${provider.displayName} (${account.displayLabel})"` for any expired eligible account,
      - `"Login to ${provider.displayName}"` (when 0 accounts exist for `provider`) or `"Login to another ${provider.displayName} account"` (when >=1 account already exists for `provider`) so users can always connect a separate account for any eligible `ProviderType` (`returnToAccounts = true`).
- **`EInkDivider(thickness = 1.dp)`**
- **Section 2 — `SIGNED-IN ACCOUNTS`**:
  - Lists every `AccountRecord` in `AccountStore`:
    - Primary text: `provider.displayName` (+ preset label if GReader)
    - Secondary text: `displayLabel` + `"Used by: Feed, Later"` (or `"Not bound to any tab"`) + `"Needs sign-in"` (`colors.danger`) if `needsReauth`.
    - Actions:
      - If `needsReauth`: `"Re-sign in"` button → `AppRoute.ConnectSource(account.provider, firstBoundTab, reauthAccountId = account.id, returnToAccounts = true)`.
      - `"Sign Out"` (`tone = EInkButtonTone.DESTRUCTIVE`) → inline `"Sign out ${account.displayLabel}?"` (plus unsynced count warning across all bound tabs) + `"Yes"` / `"No"`.
  - Bottom `"Add Account"` `EInkButton` → `EInkActivePicker` (`Readwise`, `Feedbin`, `Google Reader`) → `AppRoute.ConnectSource(provider, targetTab = null, returnToAccounts = true)`.

### 5.7 Concrete Integration Wiring (`MainActivity`, `ReaderUiState`, `ReaderViewModel`, `HomeScreen`, `ReaderScreen`)

- **`MainActivity.kt` & `FeedSyncJobService.kt` / `AppContainer.kt`**:
  - Replace `AppRoute.Login` dispatch with `AppRoute.Accounts` (`AccountsScreen(...)`) and `AppRoute.ConnectSource` (`ConnectSourceScreen(...)`).
  - Commit Android Autofill cleanly when leaving `ConnectSourceScreen` (matching `podcasts/.../MainActivity.kt`):
    ```kotlin
    val view = LocalView.current
    val route = uiState.route
    var wasOnConnectSource by remember { mutableStateOf(false) }
    LaunchedEffect(route) {
        if (wasOnConnectSource && route !is AppRoute.ConnectSource) {
            view.context.getSystemService(AutofillManager::class.java)?.commit()
        }
        wasOnConnectSource = route is AppRoute.ConnectSource
    }
    ```
  - Update `AppContainer.kt` (`accountStore.stateFlow` instead of `authStore.tokenFlow`) and `FeedSyncJobService.kt` (`hasConfiguredTab = { container.accountStore.hasAnyConfiguredTab() }` instead of `hasToken = { container.authStore.hasToken }`).
- **`ReaderUiState` & `ReaderViewModel.kt`**:
  - Replace `authStore: AuthStore` constructor dependency with `accountStore: AccountStore`, `backendRegistry: BackendRegistry`, `outboxDao: OutboxDao`. Remove `isLoggedIn: Boolean` from `ReaderUiState` (or derive `val hasAnyConfiguredTab: Boolean get() = accountSnapshot.tabBindings.values.any { it != null }`) and add:
    ```kotlin
    val accountSnapshot: AccountStoreSnapshot = AccountStoreSnapshot(),
    val tabStatusBySlot: Map<TabSlot, TabSyncStatus> = emptyMap(),
    val feedCapabilities: BackendCapabilities = BackendCapabilities(),
    val laterCapabilities: BackendCapabilities = BackendCapabilities(),
    val booksCapabilities: BackendCapabilities = BackendCapabilities(),
    val pendingOutboxCountByTab: Map<TabSlot, Int> = emptyMap(),
    val accountsButtonLabel: String = "Accounts",
    val readerToastMessage: String? = null,
    val isFetchingFullArticle: Boolean = false,
    ```
  - **Replace `observeAuthState()` (`ReaderViewModel.kt` lines 379–393)**: collect `accountStore.stateFlow` + `outboxDao.countByTab()` to update `accountSnapshot`, per-tab `BackendCapabilities` (`backendRegistry.capabilitiesFor(...)`), `pendingOutboxCountByTab`, and `accountsButtonLabel` (`if (accounts.isEmpty()) "Accounts" else "Accounts (${accounts.size})"`). **Never** navigate away from `AppRoute.Home` when tabs are unbound; await `isCoreReadyFlow.first { it }` before invoking `sessionController.recoverStartupSessionIfLoggedIn(accountStore.bindingFor(TabSlot.BOOKS) != null)`.
  - **Replace all 7 `authStore.isLoggedIn` checks in `ReaderViewModel.kt`**:
    1. Startup check (`initialLoggedIn`, line 262) → replaced by awaiting `isCoreReadyFlow` + `accountStore.bindingFor(TabSlot.BOOKS) != null`.
    2. Foreground sync/refresh triggers (lines 1282, 1291, 1399) → check `accountStore.bindingFor(targetTab) != null` (or active tab's `TabSlot` binding) instead of global `authStore.isLoggedIn`.
    3. `loadMoreArchive` / `loadMoreFeed` / list-end load-more trigger (lines 1304, 1320, 1342) → check `accountStore.bindingFor(TabSlot.LATER)` / `TabSlot.FEED` + `tabStatusBySlot[tab]?.canLoadMoreHistory == true`.
    4. Active resume / session sync guard (line 2340) → check `accountStore.hasAnyConfiguredTab()` (and `TabSlot.BOOKS` binding for reading-session flush).
  - **Replace `signOut()` (line 2457)** with `disconnectTab(tab: TabSlot)` and `signOutAccount(accountId: AccountId)`: delegate per-tab cleanup to `syncCoordinator.disconnectTab(tab)` / `syncCoordinator.signOutAccount(accountId)`, call `accountStore.bindTab(tab, null)` / `accountStore.removeAccount(accountId)`, reset `feedSeenController` if `FEED` disconnected, and clear active reader book state if `BOOKS` disconnected.
  - **Manual Fetch Full Article (`fetchFullArticleJob: Job?`)**: cancel in `cancelReaderJobsAndCaches()` (lines 2162–2172); `fetchFullArticleForActiveDoc()` sets `isFetchingFullArticle = true`, runs `syncCoordinator.fetchAndStoreFullArticle(doc.id)` on `Dispatchers.IO`, reloads the active document cleanly preserving page progress on success or shows `showReaderToast(...)` on failure, and clears `isFetchingFullArticle = false` in `finally`.
  - **In-Reader Toast (`readerToastJob: Job?`)**: `showReaderToast(message: String)` updates `readerToastMessage` and auto-dismisses after `2_500L` ms; `dismissReaderToast()` clears immediately.
- **`HomeScreen.kt` & `SyncCoordinator.kt` Provider-Neutral Sync Chrome**:
  - Replace `syncProgressFlow: StateFlow<SyncProgress>` + single `isSyncing` parameter in `HomeScreen` with `tabStatusBySlot: Map<TabSlot, TabSyncStatus>` (default `emptyMap()` for previews/tests), feeding the active tab's `TabSyncStatus` into `HomeSyncProgressBanner` and list footers.
  - Replace ALL hardcoded `"Syncing Readwise feed…"` (`HomeScreen.kt` lines 692, 783), `"Syncing Readwise books…"` (`HomeScreen.kt` lines 910, 982; `SyncCoordinator.kt` lines 350, 499), and `"Downloading Readwise books…"` (`SyncCoordinator.kt` line 1948) with provider-aware status text (e.g., `"Syncing ${tabStatus.providerDisplayName} ${tab.shortLabel.lowercase()}…"` / `"Downloading books…"`).
- **`ReaderScreen.kt`, `ReaderOverlayAndStatusBars.kt` & `core-eink/.../EInkPrimitives.kt`**:
  - `EInkToastBanner` (`EInkPrimitives.kt` line 544): add `maxLines: Int = 1` + `textAlign: TextAlign = TextAlign.Center` defaults so all existing 1-line call sites (`HomeScreen`, `podcasts/QueueScreen`) keep identical behavior while `ReaderScreen` passes `maxLines = 2`.
  - `ReaderScreen` + `ReaderBottomOverlayBar`: add `showFetchFullArticle: Boolean = false`, `isFetchingFullArticle: Boolean = false`, `onFetchFullArticle: () -> Unit = {}`. Render `"Fetch full article"` (`40.dp` `EInkIconButton` with `FullTextDownloadGlyph` in `ReaderIcons.kt`, `enabled = !isFetchingFullArticle`). When `visibleActionCount >= 6` (e.g. `FEED` article with `hasToc == true` and `showFetchFullArticle == true`), switch `ReaderBottomOverlayBar` `horizontalArrangement` from `spacedBy(14.dp)` to **`spacedBy(8.dp, Alignment.CenterHorizontally)`** so `6 * 40.dp + 5 * 8.dp + 20.dp = 300.dp <= 320.dp` fits without horizontal clipping on Mudita Kompakt!

---

## 6. Per-Tab Sync, Outbox, Cross-Tab Actions & Content Downloads

### 6.1 Per-Tab `SyncCoordinator` Isolation & Concurrency

Replace global single-lock `syncMutex` / `authSessionEpoch` with **per-tab state and synchronization**:

```kotlin
// Inside SyncCoordinator:
private val tabSyncMutexes = TabSlot.entries.associateWith { Mutex() }
private val tabLoadMoreMutexes = TabSlot.entries.associateWith { Mutex() }
private val tabFlushMutexes = TabSlot.entries.associateWith { Mutex() }
private val outboxDbMutex = Mutex() // Short in-memory/SQLite-only lock; NEVER held across network I/O
private val tabEpochs = TabSlot.entries.associateWith { AtomicLong(0L) }
```

1. **Per-Tab Epoch, Session Validation & Shared-File Prune Safety**:
   - `isTabValid(tab: TabSlot, callerEpoch: Long, expectedAccountId: AccountId): Boolean`:
     Checks `tabEpochs[tab]!!.get() == callerEpoch`, `accountStore.bindingFor(tab) == expectedAccountId`, and `accountStore.accountFor(expectedAccountId)?.needsReauth == false`.
   - Every `disconnectTab(tab)` or `signOutAccount(accountId)`:
     1. Immediately increments `tabEpochs[tab]` and calls `downloadManager.invalidateTabDownloads(tab)`.
     2. Cancels active tracked `Job` for `tab` (if any).
     3. Acquires `tabSyncMutexes[tab] -> tabLoadMoreMutexes[tab] -> tabFlushMutexes[tab] -> outboxDbMutex` in fixed deadlock-free order.
     4. Under `outboxDbMutex`, queries `idsToDelete = documentDao.getIdsByTab(tab.name)` (or `removedIds`), calls `documentDao.deleteByTab(tab.name)`, `outboxDao.deleteByTab(tab.name)`, `tabSyncStateStore.clear(tab)`, and **checks `documentDao.getById(id) == null`** before deleting local files (`articles/`, `article_images/`, `books/`, `covers/` via `pruneOrphanedCovers(documentDao.getAllBookIds().toHashSet())`, `cache/epub_assets/`).
     5. Clears tab-specific UI/tracker state (`BOOKS`: clears `lastReadBookId`, `sessionTracker.clearAndDiscard()`, `persistedBookSessionJson`; `FEED`: clears `FeedSeenController`).
   - **Invariant**: Any in-flight sync or download coroutine from an earlier `tabEpoch` checks `isTabValid` before writing to Room or disk and exits silently without resurrecting deleted rows/files. And because Readwise `useBareLocalIds = true` allows `FEED` and `LATER` to share an ID during moves, `FEED` post-reconcile cleanup MUST delete strictly via `documentDao.deleteByIdsForTab("FEED", removedIds)` under `outboxDbMutex` and prune disk content (`downloadManager.pruneDocumentContent(id, clearCover = true)`) ONLY if `documentDao.getById(id) == null` afterward (never deleting files still owned by `LATER`)!
2. **Per-Tab Status & Error Isolation**:
   - Expose `tabStatusFlow: StateFlow<Map<TabSlot, TabSyncStatus>>` (`isSyncing`, `syncProgress`, `errorMessage`, `needsReauth`, `canLoadMoreHistory`, `isLoadingMoreHistory`).
   - If `FEED` (e.g. GReader homelab offline or `401`) fails, ONLY `FEED` displays the error/re-auth prompt; `LATER` and `BOOKS` continue syncing and flushing outbox independently.
   - On `BackendException.Unauthorized` (HTTP `401` / `403` auth failure during API call — NOT S3/CDN asset fetch!):
     - Mark `accountStore.markNeedsReauth(accountId, true)` (affecting all tabs bound to `accountId`).
     - Retain all local cached DB rows, offline HTML/EPUBs, and queued `sync_outbox` mutations so offline reading continues and pending mutations flush automatically after the user re-signs in!
3. **Readwise Same-Account Delta Sync Coalescing, 24h Partial Snapshots & Shared Rate-Limit Cooldown**:
   - When `syncAll()` starts for a cycle (`syncCycleId = UUID`) and multiple tabs (`FEED`, `LATER`, `BOOKS`) share the same Readwise `AccountId` during incremental delta syncs:
     - `SyncCoordinator` computes `sharedMinWatermark` = minimum `lastSyncWatermark` among the bound Readwise tabs running incremental delta sync in this cycle, and sets `includeRawBookUrlsInDelta = true` if `BOOKS` is bound and has unscanned non-reading EPUBs.
     - `ReadwiseBackend` coalesces `/api/v3/list/?updatedAfter=<sharedMinWatermark>` inside an account-scoped `DeltaCycleCache` keyed by `(accountId, syncCycleId)` (with `withRawSourceUrl = true` when `includeRawBookUrlsInDelta`), filtering each tab's `BackendSyncResult` cleanly from that shared snapshot without firing 3× Readwise list calls!
     - **Shared 20 req/min Rate-Limit Gate**: `RateLimitExecutor` tracks a shared per-`(provider, serverHost, accountId)` `cooldownUntilMs` timestamp so a `429 Retry-After` pauses all concurrent tabs sharing that token together.
     - **24h Routine Full-Sync Partial Snapshots**: `ReadwiseBackend` sets `authoritativeLocations = setOf(NormalizedArticleLocation.LATER)` (and `isAuthoritativeBookSnapshot = true`) on 24h routine sync vs `setOf(FEED, LATER, ARCHIVE)` on manual `forceFullSync`, preserving exact `CatalogReconciler` `feedAndArchiveIncrementalOnly` semantics.
     - When Readwise delta moves a document between `feed` ↔ `later`/`archive` AND BOTH `FEED` and `LATER` share that Readwise account: `LATER` upsert writes `tabSlot = 'LATER'` while `FEED` only deletes `WHERE tabSlot = 'FEED' AND id IN (:movedOutIds)` and checks `documentDao.getById(id) == null` before pruning disk files.

### 6.2 `FeedSyncJobService` & `FeedSyncScheduler`

- `FeedSyncScheduler.ensureScheduled(context)` is scheduled whenever `accountStore.hasAnyConfiguredTab()` is true (`tabBindings.values.any { it != null }`) and cancelled when all 3 tabs are unbound (`tabBindings.values.all { it == null }`).
- `FeedSyncJobService.onStartJob`:
  - **MUST await `container.isCoreReadyFlow.first { it }`** inside `launchSyncJob` before inspecting `accountStore` or calling `syncCoordinator` — eliminating the cold-start race where an early job wakeup could observe unmigrated `AccountStore` state before `prewarmAsync()` finishes and erroneously call `FeedSyncScheduler.cancel` or collide with `ensureIntegrity()`.
  - Checks `hasConfiguredTab = { container.accountStore.hasAnyConfiguredTab() }`.
  - Runs `container.syncCoordinator.syncAll(forceFullSync = false)`, which iterates configured tabs independently (skipping any tab whose bound account has `needsReauth == true`).

### 6.3 `CatalogReconciler`, Legacy Outbox Compatibility, `401` Guard & Pure Boolean `isFavorite`

- **`CatalogReconciler` Normalized Refactoring & Cross-Tab Guards**:
  - Refactor `CatalogReconciler` completely off Readwise DTOs (`ReaderApiDocument`, `ReadwiseBook`, `ReadwiseTags`) onto `NormalizedDocument`, `NormalizedBook`, `NormalizedArticleLocation`, `(tabSlot: TabSlot, accountId: AccountId, useBareLocalIds: Boolean)`, `documentDao.getByTab(tabSlot.name)`, and `outboxDao.getOrderedForTab(tabSlot.name)`.
  - **Cross-Tab `MOVE_TO_LATER` Preservation during `FEED` Reconcile**: Before upserting incoming `FEED` `NormalizedDocument`s, compute `candidateIds` and query `existingAnyTab = documentDao.getByIds(candidateIds).associateBy { it.id }` and `pendingAnyTab = outboxDao.getByDocIds(candidateIds).groupBy { it.docId }`. Skip any incoming `FEED` item where `existingAnyTab[id]?.tabSlot == "LATER"` OR `pendingAnyTab[id]?.any { it.mutationType == MutationTypes.MOVE_TO_LATER } == true` so background `FEED` sync never yanks an offline-moved article back out of `LATER`.
  - **`isFullTextFetched` Preservation Guard**: When reconciling remote `NormalizedDocument` against `local = existingTabDocs[id]`, if `local?.isFullTextFetched == true && !remote.isFullTextContent`, retain `isFullTextFetched = true`, `isDownloaded = local.isDownloaded`, `localContentPath = local.localContentPath`, and locally computed `charCount`/`wordCount`/`readingMinutes` (never regressing fetched full text back to an RSS excerpt).
- **Legacy v7 JSON `@JsonNames` Compatibility**:
  - Annotate `@OptIn(ExperimentalSerializationApi::class) @JsonNames("readwiseBookId") val remoteBookId: String? = null` on `FinishBookMutationPayload`, `RestartBookMutationPayload`, `SetBookStatusMutationPayload`, `CompletedBookSession`, and `PersistedBookSession` so pre-migration v7 `sync_outbox` rows and `persistedBookSessionJson` deserialize without error.
  - Keep `SetFavoriteMutationPayload` backward-compatible with v7 `fallbackTags: List<String>` JSON arrays alongside v8 opaque `tagsJson`:
    ```kotlin
    @Serializable
    data class SetFavoriteMutationPayload(
        val isFavorite: Boolean,
        val opaqueTagsJson: String? = null,
        val fallbackTags: List<String> = emptyList(),
    )
    ```
    `SyncOutboxProcessor` passes `payload.opaqueTagsJson ?: existingDoc?.tagsJson ?: SharedJson.json.encodeToString(payload.fallbackTags)` as `knownOpaqueTagsJson` without parsing `"favorites"` in `:app`.
- **`SyncOutboxProcessor.handleOutboxFailureLocked` `401`/`Unauthorized` Short-Circuit**:
  - Inspect `err is BackendException.Unauthorized` **first** (immediately after `CancellationException` and **before** `idsToDrop` / `idsToIncrement` checks):
    - Call `accountStore.markNeedsReauth(accountId, true)`.
    - Increment `attemptCount` for **0** rows and drop **0** rows (preserving all offline mutations across any number of background wakeups while signed-out/expired).
    - Abort remaining mutations in `flushPendingOutboxForTab(tab)` early with `OutboxFlushOutcome(allSucceeded = false, unauthorized = true, lastErrorMessage = errMsg)`.
  - Treat `err is BackendException.PermanentProtocol` (and `IllegalArgumentException`) as `isPermanentError = true`; treat `IOException`, `BackendException.RateLimited`, and `BackendException.TransientServer` as `isTransientError = true`.
- **Pure Boolean `isFavorite` Across `:app`**:
  - `FavoriteMutationQueue.kt`, `ReaderViewModel.kt`, `CatalogReconciler.kt`, and `SyncOutboxProcessor.kt` operate strictly on `isFavorite: Boolean` (`documentDao.updateFavoriteState(id, isFavorite)` + opaque `tagsJson`), while `ReadwiseBackend.setFavorite(...)` handles Readwise `"favorites"` tag merging via `internal object ReadwiseTags`.

### 6.4 Cross-Tab `"Save to Later"` & Unconfigured Toast

**Exact HEAD (`2afb049`) Entry Points:**
1. `ReaderOverlayAndStatusBars.kt`: `ReaderBottomOverlayBar` `ClockGlyph` button (`onSaveFeedToLater`, shown when `doc?.isFeed == true`).
2. `ReaderScreen.kt` + `ReaderOverlayAndStatusBars.kt`: `ReaderLinkActionSheet` `"Save to Later"` button (`onSaveToLater`, shown on inline link/embed taps in E-Ink mode).
*(Note: commit `f6e26c3` intentionally replaced "Save to Later" on `FinalPageInlineActionBar` for Feed items with `"Add to Favorites"` / `"Favorited"` + `"Mark Unseen"`.)*

**Dispatch Logic (`ReaderViewModel` + `SyncCoordinator`):**
1. **Later Tab Unconfigured (`accountStore.bindingFor(TabSlot.LATER) == null`)**:
   - In `ReaderViewModel.saveActiveFeedArticleToLater()` and `saveLinkUrlToLater(url)`: check `accountStore.bindingFor(TabSlot.LATER) == null` **FIRST** (before mutating `activeDoc`, `sessionSeenIds`, or outbox!).
   - Dismiss `ReaderLinkActionSheet` / close `showOverlay` cleanly without mutating `activeDoc` or `sessionSeenIds`.
   - Emit non-animated `EInkToastBanner` pill at bottom-center of `ReaderScreen`:
     `"Connect a Later source in the Later tab to save articles."`
   - **Toast Placement Safety in `ReaderScreen.kt`**: Position `ReaderScreen`'s `EInkToastBanner` above the bottom overlay/chrome (`padding(bottom = if (showOverlay) 64.dp else 16.dp)` or anchored inside the top box above `ReaderBottomOverlayBar`) so bottom-bar triggered toasts (`"Fetching full article…"`, `"Full article loaded"`, `"Connect a Later source..."`) are never occluded by the `52.dp` `ReaderBottomOverlayBar`.
   - **Required `:core-eink` `EInkToastBanner` Fix (`EInkPrimitives.kt` line 544)**: `EInkToastBanner` currently hardcodes `maxLines = 1` without `textAlign`. Add optional `maxLines: Int = 1` default + `textAlign: TextAlign = TextAlign.Center` in `EInkToastBanner` (`EInkPrimitives.kt`) and pass `maxLines = 2` from `ReaderScreen.kt` so the 55-character message wraps cleanly within `320 dp` Mudita Kompakt without breaking existing 1-line callers (`HomeScreen`, `podcasts/QueueScreen`).
   - Auto-hide after `2_500L` ms when `isLifecycleResumed && isScreenInteractive` (0 Hz when screen-off/paused).
2. **Later Tab Configured (`laterAccount != null`)**:
   - Check `laterCapabilities.supportsSaveUrl` (if false, show toast `"${laterAccount.provider.displayName} does not support saving URLs."`).
   - **Same-Account In-Place Move** (`feedAccountId == laterAccountId && laterCapabilities.canMoveFromFeedInPlace`, i.e. Readwise Feed + Readwise Later):
     - From `ReaderBottomOverlayBar` (`saveActiveFeedArticleToLater`): move doc in-place (`tabSlot = LATER`, `location = LATER`, `isSeen = true`), enqueue `MARK_SEEN` (if unseen) + `MOVE_TO_LATER` in `LATER` outbox (handled by `LaterBackend.bulkSetSeen` + `LaterBackend.moveToLater`), flush `LATER` outbox, auto-download if needed.
     - From `ReaderLinkActionSheet` (`saveLinkUrlToLater(url)`): check matching `FEED`/`ARCHIVE` doc in Readwise account or enqueue `SAVE_URL_TO_LATER` in `LATER` outbox.
   - **Cross-Account / Cross-Backend OR `!laterCapabilities.canMoveFromFeedInPlace`** (e.g., GReader/Feedbin Feed → Readwise Later, OR Feedbin Feed → Feedbin Pages Later):
     - From `ReaderBottomOverlayBar` (`saveActiveFeedArticleToLater`): resolve `targetUrl = resolveExternalHttpUrl(doc.sourceUrl)`. If null, show toast `"No article URL available to save."` and return. Mark the open Feed article seen (`feedSeenController` + `FEED` outbox `MARK_SEEN`) while **preserving `activeDoc.tabSlot = FEED` and `activeDoc.location = FEED`** (so `activeDoc` stays a Feed doc in Reader). Show toast `"Saved to Later"`.
     - From `ReaderLinkActionSheet`: use `targetUrl`, do not mark the host document seen, show toast `"Saved to Later"`.
     - In `SyncCoordinator.saveExternalUrlToLater(targetUrl)`:
       - Check existing `LATER` docs matching `targetUrl` **scoped strictly to `laterAccount.id`** (add `ReaderDocumentDao.getByTabAndAccount(tabSlot: String, accountId: String): List<ReaderDocumentEntity>` `WHERE tabSlot = :tabSlot AND accountId = :accountId` so stale/orphan rows from another `accountId` never match!):
         - If already in `LATER` (`location == LATER`), done (no duplicate outbox row).
         - If in `LATER` (`location == ARCHIVE`) and `laterCapabilities.supportsArchive`, un-archive via `MOVE_TO_LATER` (`tabSlot = LATER`).
         - Otherwise enqueue `SAVE_URL_TO_LATER` (`docId = buildSaveUrlOutboxDocId(laterAccount.id, targetUrl)`, `tabSlot = LATER`, `accountId = laterAccount.id`), flush `LATER` outbox (`laterBackend.saveUrl(...)`), and reconcile the returned `SavedRemoteDoc` (using inline `SavedRemoteDoc.document` immediately if present, as in Feedbin Pages, or calling `laterBackend.fetchArticleHtml(...)` for Readwise) + download inline images if `canDownload`.

### 6.5 Inline RSS HTML Caching, Asset Download Migration & Manual `"Fetch Full Article"`

1. **Migrating `ContentDownloadManager`, `MonochromeArtworkRepository` & `EpubRemoteOpfSniffer` off `ReaderApi`**:
   - Inject `AssetDownloader` + a `(TabSlot, AccountId) -> BackendHandle?` resolver into `ContentDownloadManager`, `AssetDownloader` into `MonochromeArtworkRepository`, and `AssetDownloader` into `EpubRemoteOpfSniffer` (catching `BackendException` on `statusCode == 400 || statusCode == 403` for 1x S3 `raw_source_url` refresh via `BooksBackend.refreshBookDownloadUrl`, and using `BooksBackend.preloadRawBookUrls` for batch unscanned EPUB sniffing in `SyncCoordinator`).
   - Update `ReaderTestFakes` with fake `FeedBackend`/`LaterBackend`/`BooksBackend`/`AssetDownloader`/`AccountStore` implementations for Stage 1 tests.
2. **Offline Inline RSS Caching During Sync (Separate Unpinned Budget!)**:
   - Whenever `FeedBackend` (`Feedbin`, `GReader`) or `LaterBackend` (`Feedbin Pages`) returns `NormalizedDocument` with non-blank `htmlContent`:
     - **Explicit Preserve-Full-Text Check**: Check `val existingLocal = existingTabDocs[doc.id]` **before** persisting HTML; if `existingLocal?.isFullTextFetched == true && !remoteDoc.isFullTextContent`, **skip `persistInlineArticleHtml(...)`** so routine RSS sync never overwrites a previously fetched full-text article on disk with RSS excerpt HTML!
     - Otherwise, even for `FEED` items (and `LATER` items), `SyncCoordinator` immediately persists `htmlContent` to `articles/<SafeKey(doc.id)>.html` via `ContentDownloadManager.persistInlineArticleHtml(doc, htmlContent, isFullText = remoteDoc.isFullTextContent, downloadInlineImages = false)` (**do NOT eagerly download inline images across 500–2,000 RSS entries during `FEED` sync** — inline images for `FEED` items download lazily on open / Wi-Fi backfill while `LATER` items still download inline images normally).
     - Result: RSS feeds and Feedbin Pages excerpts open **instantaneously 100% offline** immediately after sync without a second per-item network fetch or excessive background image bandwidth.
   - **Partitioned Cache Eviction (`evictStaleOrExcessUnpinnedCache`)**:
     - Today `SyncCoordinator` applies one global `MAX_UNPINNED_CACHED_DOCS = 25` across `documentDao.getAll()`, which would immediately delete 95%+ of inline RSS HTML *and* evict `ARCHIVE` / non-reading `BOOKS` caches!
     - Partition eviction into two independent budgets:
       1. **`LATER` (`ARCHIVE`) + `BOOKS` (`!READING`) + Readwise `FEED`**: Keep exact existing `MAX_UNPINNED_CACHED_DOCS = 25` + `7d` TTL budget (100% Readwise parity).
       2. **RSS-inline `FEED` (`Feedbin` / `GReader`)**: Separate `MAX_CACHED_RSS_FEED_HTML_DOCS = 500` + `14d` TTL budget (evicting `isSeen` / oldest first past 500 or 14 days), while `clearUnpinnedCache()` (`Dev Settings`) still clears all unpinned docs except `LATER` and `READING` `BOOKS`.
     - If an evicted `FEED` HTML is tapped while online, `downloadArticle` re-fetches via `feedBackend.fetchArticleHtml(account, doc.remoteId)`!
     - `LATER` items (including Feedbin Pages) remain pinned (`isPinnedDocument == true`).
3. **Manual `"Fetch Full Article"` (`capabilities.supportsManualFullTextFetch == true`)**:
   - **UI Entry Point**: In `ReaderBottomOverlayBar` (`ReaderOverlayAndStatusBars.kt`), for non-book articles (`doc != null && !doc.isBook`) where `activeDocCapabilities.supportsManualFullTextFetch && !doc.isFullTextFetched`, render a `40.dp` `EInkIconButton` (`FullTextDownloadGlyph` in `ReaderIcons.kt`, `contentDescription = "Fetch full article"`). Disabled while `state.isFetchingFullArticle == true`.
   - **Execution Flow (`ReaderViewModel.fetchFullArticleForActiveDoc()`)**:
     1. If `!networkMonitor.isOnline`: show `EInkToastBanner("Offline — showing saved feed excerpt")` and exit without modifying disk/DB.
     2. Set `isFetchingFullArticle = true`; show `EInkToastBanner("Fetching full article…")`.
     3. Call `syncCoordinator.fetchAndStoreFullArticle(doc.id)`:
        - Resolve bound `account` + `FeedBackend`/`LaterBackend` for `doc.tabSlot`.
        - Verify `isTabValid(doc.tabSlot, callerEpoch, account.id)`.
        - Call `backend.fetchFullArticleHtml(account, doc.remoteId, doc.extractedContentUrl)`.
        - On non-null `ExtractedArticleContent` with non-blank `htmlContent`:
          - Cap UTF-8 bytes (`MAX_HTML_BYTES = 8 MB`), atomically write `articles/<SafeKey(doc.id)>.html`.
          - Download newly discovered inline images (deleting stale `.fail` markers if needed).
          - Update Room `documentDao.updateFullTextState(...)`: `isFullTextFetched = true`, `isDownloaded = true`, updated `charCount`, `wordCount`, `readingMinutes`, and refreshed `title`/`author`/`sourceUrl` (if improved).
     4. On success in `ReaderViewModel`:
        - Clear `PageLayoutEngine` cache for `doc.id`, set `anchoredCharOffset = 0`, `anchoredProgress = 0f`, reload `ParsedDocument` via `downloadManager.loadParsedDocument(...)`, re-paginate, and show `EInkToastBanner("Full article loaded")`.
     5. On failure (`403`/`404` after 1x URL refresh, extraction unavailable/empty, or network error):
        - Keep existing cached RSS HTML untouched, leave `isFullTextFetched = false`, show `EInkToastBanner("Full article unavailable — keeping feed copy")`.

---

## 7. Stage 2 Backend Protocol Specifications

### 7.1 Feedbin Custom API v2 (`FeedbinBackend` — `FEED` & `LATER` via Pages)

- **Factory & Base URL**:
  - `createFeedbinProvider(callFactory: Call.Factory, accountExtrasStore: AccountExtrasReader, baseUrl: String = "https://api.feedbin.com"): ReaderBackendProvider` (strictly HTTPS port 443 in production; `baseUrl` injectable for `MockWebServer` tests).
- **`@Serializable` DTOs (`FeedbinModels.kt`)**:
  ```kotlin
  @Serializable data class FeedbinSubscriptionDto(val id: Long, @SerialName("feed_id") val feedId: Long, val title: String? = null, @SerialName("feed_url") val feedUrl: String? = null, @SerialName("site_url") val siteUrl: String? = null)
  @Serializable data class FeedbinFeedDto(val id: Long, val title: String? = null, @SerialName("feed_url") val feedUrl: String? = null, @SerialName("site_url") val siteUrl: String? = null)
  @Serializable data class FeedbinIconDto(val host: String, val url: String)
  @Serializable data class FeedbinEntryDto(val id: Long, @SerialName("feed_id") val feedId: Long, val title: String? = null, val author: String? = null, val summary: String? = null, val content: String? = null, val url: String? = null, @SerialName("extracted_content_url") val extractedContentUrl: String? = null, @SerialName("published") val publishedIso: String? = null, @SerialName("created_at") val createdAtIso: String? = null)
  @Serializable data class FeedbinExtractedContentDto(val title: String? = null, val content: String? = null, val author: String? = null, val url: String? = null, val domain: String? = null, @SerialName("word_count") val wordCount: Int? = null, @SerialName("date_published") val datePublishedIso: String? = null)
  @Serializable data class FeedbinUnreadRequest(@SerialName("unread_entries") val unreadEntries: List<Long>)
  @Serializable data class FeedbinStarredRequest(@SerialName("starred_entries") val starredEntries: List<Long>)
  @Serializable data class FeedbinCreatePageRequest(val url: String)
  @Serializable data class FeedbinAccountExtras(@SerialName("pages_feed_id") val pagesFeedId: Long? = null, @SerialName("is_authoritative") val isAuthoritative: Boolean = false)
  ```
- **Authentication & HTTP Request Rules**:
  - HTTP Basic Auth: `Authorization: Basic ${Base64(email + ":" + password)}` (UTF-8).
  - Verify via `GET /v2/authentication.json`: `200 OK` → valid; `401` → invalid credentials (`AuthVerificationResult.Failure`).
  - **Mandatory `Content-Type: application/json; charset=utf-8`**: ALL `POST` and `DELETE` requests with JSON bodies (`/v2/unread_entries.json`, `/v2/starred_entries.json`, `/v2/pages.json`) MUST send `Content-Type: application/json; charset=utf-8` (`"application/json; charset=utf-8".toMediaType()`), otherwise Feedbin returns HTTP `415 Unsupported Media Type`.
  - **CRITICAL SAME-ORIGIN SECURITY GUARD**: `Authorization: Basic ...` must ONLY be attached when `url` matches the configured Feedbin API origin (`https://api.feedbin.com:443` or injected test origin), including parsed **`Link: <...>; rel="next"` pagination URLs**! **NEVER** follow or send Basic Auth to an off-origin `Link` URL, `extracted_content_url`, favicon `icons.json` CDN URLs, or inline article image URLs!
- **Rate Limits & Response Caps**:
  - `16 MB` max JSON response size, `8 KB` max error body, `429` / `503` backoff via shared `RateLimitExecutor`.
- **Feed Sync (`syncFeed`)**:
  1. Read `knownPagesFeedId` from `accountExtrasStore.getAccountExtrasJson(account.id)` (`FeedbinAccountExtras`).
  2. Fetch subscriptions (`GET /v2/subscriptions.json`): extract `feed_id`, custom `title` (`sourceName`), `site_url` (`feedHomeUrl`), `feed_url`. Build `subscribedByFeedId: Map<Long, FeedbinSubscriptionDto>`.
  3. Fetch icons (`GET /v2/icons.json`): returns `List<FeedbinIconDto>`. Index by normalized lowercase host (and host without `www.`) so each entry resolves `sourceIconUrl` from `site_url` host (or `feed_url` host fallback).
  4. Fetch authoritative state sets:
     - `GET /v2/unread_entries.json` → `unreadIds: Set<Long>`
     - `GET /v2/starred_entries.json` → `starredIds: Set<Long>`
  5. Fetch entries:
     - **Bootstrap / Force-Full**:
       - Call `GET /v2/entries.json?since=<30d_ago_iso>&mode=extended&per_page=100` following validated same-origin `Link: <...>; rel="next"` headers (capped at e.g. `20` pages = `2,000` entries).
       - Also diff any `unreadIds` not yet retrieved from the 30-day window, take `.sortedDescending().take(500)` (never assume `unread_entries.json` is pre-sorted newest-first!), and batch-fetch via `GET /v2/entries.json?ids=<comma_joined>&mode=extended` in chunks of **`<= 100` IDs**.
     - **Incremental**:
       - Call `GET /v2/entries.json?since=<lastWatermark - 2m overlap>&mode=extended&per_page=100` following validated same-origin `Link` `rel="next"`.
       - Also fetch any newly-starred or newly-unread IDs not already in Room via `ids=` chunks of `<= 100`.
       - Reconcile `isSeen = entry.id !in unreadIds` and `isFavorite = entry.id in starredIds` across ALL local Feedbin `FEED` rows (respecting pending `MARK_SEEN`/`MARK_UNSEEN`/`SET_FAVORITE` outbox rows!).
  6. **Pages Exclusion Filter**:
     - Keep ONLY entries where `entry.feedId in subscribedByFeedId && entry.feedId != knownPagesFeedId`! Pages entries NEVER appear in the `Feed` tab.
  7. **Mapping & On-Demand `fetchArticleHtml`**:
     - `htmlContent = entry.content ?: entry.summary?.let { "<p>${HtmlEntities.escape(it)}</p>" }`
     - `isFullTextContent = false`
     - `extractedContentUrl = PlainTextSanitizer.sanitizeHttpUrl(entry.extractedContentUrl)`
     - `sourceUrl = PlainTextSanitizer.sanitizeHttpUrl(entry.url)`
     - `feedId = entry.feedId.toString()`, `feedHomeUrl = sub.siteUrl`, `sourceIconUrl = resolvedIconUrl`
     - `FeedBackend.fetchArticleHtml` & `LaterBackend.fetchArticleHtml`: call `GET /v2/entries/{remoteId}.json?mode=extended` and return `NormalizedArticleHtml(htmlContent = entry.content ?: entry.summary?.let { "<p>${HtmlEntities.escape(it)}</p>" } ?: return null, isFullText = false, sourceUrl = ...)`.
- **Feed Writes**:
  - `bulkSetSeen`:
    - `seen == true` → `DELETE /v2/unread_entries.json` (`Content-Type: application/json; charset=utf-8`) body `FeedbinUnreadRequest(ids)` in chunks **`<= 1000` IDs**; parse returned JSON array of affected IDs (any sent ID omitted from the response for deleted/unsubscribed entries maps to `permanentFailedRemoteIds`).
    - `seen == false` → `POST /v2/unread_entries.json` (`Content-Type: application/json; charset=utf-8`) body `FeedbinUnreadRequest(ids)` in chunks **`<= 1000` IDs** (parse returned JSON array similarly).
  - `setFavorite`:
    - `isFavorite == true` → `POST /v2/starred_entries.json` (`Content-Type: application/json; charset=utf-8`) body `FeedbinStarredRequest(listOf(id))`.
    - `isFavorite == false` → `DELETE /v2/starred_entries.json` (`Content-Type: application/json; charset=utf-8`) body `FeedbinStarredRequest(listOf(id))`.
- **Later via Feedbin Pages (`LaterBackend`)**:
  - **Save URL**: `POST /v2/pages.json` (`Content-Type: application/json; charset=utf-8`) with body `FeedbinCreatePageRequest(cleanUrl)`:
    - `201 Created` / `200 OK`: parse `FeedbinEntryDto` (including `id`, `feed_id`, `content`, `extracted_content_url`). Map HTTP **`422 Unprocessable Entity`** (invalid/blocked URL) to `BackendException.PermanentProtocol(422, ...)` so `SAVE_URL_TO_LATER` does not burn 10 retries!
    - **Account-Level Authoritative `pagesFeedId` Persistence**: Immediately persist `FeedbinAccountExtras(pagesFeedId = createdEntry.feedId, isAuthoritative = true)` via `accountExtrasStore.setAccountExtrasJson(account.id, json)` (account-scoped so BOTH `FEED` exclusion and `LATER` Pages sync share `pagesFeedId` even when used standalone!). Return `SavedRemoteDoc(remoteId = createdEntry.id.toString(), canonicalUrl = createdEntry.url, document = mappedLaterDoc)`.
  - **Deterministic `pagesFeedId` Detection & First-Time Account Handling**:
    - Read `pagesFeedId` from `accountExtrasStore.getAccountExtrasJson(account.id)`.
    - Always fetch **`GET /v2/subscriptions.json`** (`subscribedFeedIds: Set<Long>`) inside `LaterBackend.syncLaterAndArchive` (even if Feedbin `FEED` is unbound, e.g., when Feed uses GReader/Readwise!) so regular RSS `unreadIds` never leak into Pages fallback scans.
    - If `pagesFeedId != null`:
      1. Fetch `GET /v2/unread_entries.json` (`unreadIds`), `GET /v2/starred_entries.json` (`starredIds`), and page `GET /v2/feeds/{pagesFeedId}/entries.json?mode=extended&per_page=100` up to 5 pages (recording `Link rel="next"` as `historyCursor` for `loadMoreArchive` and setting `authoritativeLocations = setOf(NormalizedArticleLocation.LATER)`).
      2. If any `unreadIds` not in `subscribedFeedIds` were missed by the first 5 Pages pages (e.g. >500 archived pages above an older unread page), fetch those remaining non-subscribed `unreadIds` via `entries.json?ids=...` (`<= 100` chunks) and keep ONLY entries where `entry.feedId == pagesFeedId` so `LATER` (`unread`) stays complete!
      3. Map `entry.id in unreadIds` → `NormalizedArticleLocation.LATER`; `entry.id !in unreadIds` → `NormalizedArticleLocation.ARCHIVE`.
    - If `pagesFeedId == null` (pre-existing Feedbin account before first `POST /v2/pages.json` from this app, OR brand new Feedbin account that has never saved a page yet):
      1. Fetch `subscribedFeedIds`, `unreadIds`, `starredIds`, and recent `GET /v2/entries.json?since=<30d>&mode=extended&per_page=100` (+ `.sortedDescending().take(500)` `unreadIds` via `ids=` chunks).
      2. Inspect distinct candidate `feed_id` values where `feedId !in subscribedFeedIds`:
         - Note `FeedbinEntryDto` JSON has no feed-level title/URL traits (and unsubscribed/deleted RSS feeds can remain in recent history!). Therefore, for each distinct candidate `feedId` (up to e.g. 5 candidates), call **`GET /v2/feeds/{candidateId}.json`** (`404`/`403` on deleted/private feeds returns null and advances cleanly to the next candidate without aborting sync!) and accept ONLY the feed whose `title.equals("Pages", ignoreCase = true)` and/or `feed_url` matches Feedbin's Pages feed pattern (`feedbin.com/pages`). Persist discovered `pagesFeedId` via `accountExtrasStore.setAccountExtrasJson(...)`.
         - If 0 non-subscribed entries exist or none verifies as Feedbin Pages: sync succeeds cleanly returning **0 items** (`authoritativeLocations = emptySet()`, `historyExhausted = true`) without latching onto an unsubscribed RSS feed. As soon as the user saves a URL (`POST /v2/pages.json`), Feedbin returns `createdEntry.feedId`, which is persisted permanently!
  - **Later / Archive Mutations**:
    - `archiveArticle`: `DELETE /v2/unread_entries.json` (`Content-Type: application/json; charset=utf-8`) with `FeedbinUnreadRequest(listOf(entryId))`.
    - `moveToLater`: `POST /v2/unread_entries.json` (`Content-Type: application/json; charset=utf-8`) with `FeedbinUnreadRequest(listOf(entryId))`.
    - `bulkSetSeen`: **Strict no-op default** returning `BulkMutationOutcome()` on `FeedbinBackend`'s `Later` implementation (never call `DELETE /v2/unread_entries.json` from `LaterBackend.bulkSetSeen`, because "unread" means `LATER` and "read" means `ARCHIVE` in Feedbin Pages — cross-tab Feed saves use `FeedBackend.bulkSetSeen` for the Feed copy + `LaterBackend.saveUrl`!).
    - `loadMoreArchive`: pages `GET /v2/feeds/{pagesFeedId}/entries.json?mode=extended&per_page=100&page=N` (using validated same-origin `Link rel="next"` cursor) and maps read entries to `ARCHIVE`.
  - **Capabilities**: `supportsRemoteProgressSync = false`, `canMoveFromFeedInPlace = false`, `supportsArchive = true`, `supportsSaveUrl = true`, `supportsManualFullTextFetch = true`, `supportsFavorites = true`.
- **Manual Full-Text Fetch (`fetchFullArticleHtml`)**:
  1. Resolve `targetUrl`: use `cachedExtractedUrl` if valid `http(s)`; otherwise fetch `GET /v2/entries/{remoteId}.json?mode=extended` (with Basic Auth) to get `extracted_content_url`. If still null/blank, return `null`.
  2. Fetch `targetUrl` using `callFactory` **strictly WITHOUT `Authorization` header** (signed Mercury/CDN host such as `extract.feedbin.com` / CloudFront; `includeAuth = false`).
  3. If response is `403`, `404`, or `410` (expired signed URL) and we used `cachedExtractedUrl`:
     - Re-fetch `GET /v2/entries/{remoteId}.json?mode=extended` **1x** to get a fresh `extracted_content_url`.
     - Retry the unauthenticated `GET` on the fresh URL **1x**.
  4. Parse JSON response `FeedbinExtractedContentDto` with bounded `16 MB` reader. Return `ExtractedArticleContent` only if `content` is non-blank.

### 7.2 Generic Google Reader API (`GReaderBackend` — `FEED` Only)

- **Factory Wiring & `@Serializable` DTOs (`GReaderModels.kt`)**:
  - `createGReaderProvider(callFactory: Call.Factory, credentialsUpdater: AccountCredentialsUpdater): ReaderBackendProvider` (`DefaultBackendRegistry` passes `AccountStore` as `credentialsUpdater` so transparent `ClientLogin` refreshes persist updated `authToken` in `AuthCredentials.GReaderCredentials`!).
  ```kotlin
  @Serializable data class GReaderClientLoginJson(@SerialName("Auth") val auth: String? = null, @SerialName("Error") val error: String? = null)
  @Serializable data class GReaderSubscriptionListDto(val subscriptions: List<GReaderSubscriptionDto> = emptyList())
  @Serializable data class GReaderSubscriptionDto(val id: String, val title: String? = null, val url: String? = null, @SerialName("htmlUrl") val htmlUrl: String? = null, @SerialName("iconUrl") val iconUrl: String? = null)
  @Serializable data class GReaderItemIdsResponseDto(val itemRefs: List<GReaderItemRefDto> = emptyList(), val continuation: String? = null)
  @Serializable data class GReaderItemRefDto(val id: String, val timestampUsec: String? = null)
  @Serializable data class GReaderStreamContentsDto(val items: List<GReaderItemDto> = emptyList(), val continuation: String? = null)
  @Serializable data class GReaderItemDto(val id: String, val title: String? = null, val author: String? = null, val published: Long? = null, val crawlTimeMsec: String? = null, val timestampUsec: String? = null, val categories: List<String> = emptyList(), val summary: GReaderContentBodyDto? = null, val content: GReaderContentBodyDto? = null, val canonical: List<GReaderLinkDto> = emptyList(), val alternate: List<GReaderLinkDto> = emptyList(), val origin: GReaderOriginDto? = null)
  @Serializable data class GReaderContentBodyDto(val content: String? = null)
  @Serializable data class GReaderLinkDto(val href: String? = null)
  @Serializable data class GReaderOriginDto(val streamId: String? = null, val title: String? = null, val htmlUrl: String? = null)
  ```
- **Presets & URL Normalization (`GReaderUrlNormalizer`)**:
  - Trim whitespace and trailing `/`.
  - Strip accidental `/reader/api/0...` or `/accounts/ClientLogin` suffixes if pasted.
  - `FRESHRSS`: if path does not end with `/api/greader.php` (case-insensitive), append `/api/greader.php`.
  - `BAZQUX`: fixed **`https://bazqux.com`** (official BazQux API host — do NOT use `www.bazqux.com`, which issues a redirect that strips OkHttp `Authorization`).
  - `MINIFLUX`: keep root URL (endpoints sit at `<base>/accounts/ClientLogin` and `<base>/reader/api/0/...`). *Note: Miniflux implements a partial subset of Google Reader routes; explicitly verify `stream/items/ids` (`s=user/-/state/com.google/read`, `ot=`, `c=`) and `stream/items/contents` compatibility during testing.*
  - `THE_OLD_READER`: fixed `https://theoldreader.com`.
  - `CUSTOM`: normalized root/API URL as entered.
- **HTTPS vs Local Homelab HTTP Security Policy & `StrictTransportGuardInterceptor`**:
  - **Strict Validation (`GReaderUrlNormalizer.validateBaseUrl`)**:
    - `https://` is accepted for all valid hosts with port `1..65535`.
    - `http://` is **REJECTED** on public domains/IPs (`"Use HTTPS for remote servers. HTTP is permitted only for local LAN/homelab addresses."`) so `ClientLogin` passwords and `GoogleLogin` tokens never traverse public networks unencrypted.
    - `http://` is permitted **ONLY** for validated local/private/homelab hosts: `localhost`, `.local`, `.lan`, `.home.arpa`, IPv4 loopback (`127.0.0.0/8`), RFC 1918 (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`), link-local (`169.254.0.0/16`), CGNAT/Tailscale (`100.64.0.0/10`), and IPv6 loopback/ULA (`::1`, `fc00::/7`, `fe80::/10`).
  - **Android Manifest / Network Security Config (`reader/app`)**:
    - Currently `AndroidManifest.xml` has `android:usesCleartextTraffic="false"`, which causes Android `NetworkSecurityPolicy` to block even `http://192.168.1.50`! Because Android `<domain-config>` `<domain>` elements do **NOT** support IP addresses or CIDR ranges (`192.168.*`, `10.*`), `<domain-config>`-only rules would still break IP-based homelabs!
    - Therefore: update `AndroidManifest.xml` to `android:networkSecurityConfig="@xml/network_security_config"` (removing `usesCleartextTraffic="false"`), set `<base-config cleartextTrafficPermitted="true" />` in `res/xml/network_security_config.xml`, **AND** wire a mandatory **OkHttp network interceptor (`StrictTransportGuardInterceptor`, registered via `.addNetworkInterceptor(...)`)** in `AppContainer` (`allowLoopbackHttpForTest: Boolean = false` — strictly `false` in production!):
      1. Inspect **ALL THREE** of `initialUrl = chain.call().request().url`, `hopUrl = chain.request().url`, and `peerAddress = (chain.connection()?.route()?.socketAddress as? InetSocketAddress)?.address`.
      2. Block cleartext `http://` on ALL hops EXCEPT when BOTH `initialUrl` and `hopUrl` match a registered local-LAN GReader `AccountRecord` origin (`isLocalOrPrivateHost`) **and** `peerAddress` is actually local/loopback/RFC1918/link-local/CGNAT/ULA (or `allowLoopbackHttpForTest && peerAddress?.isLoopbackAddress == true` in MockWebServer unit tests).
      3. Block `https:// -> http://` protocol downgrade redirects unconditionally (`initialUrl.isHttps && !hopUrl.isHttps` throws `IOException`).
      4. Block DNS rebinding / SSRF redirects: when `initialUrl` is a public origin (non-local host, unless `allowLoopbackHttpForTest && peerAddress?.isLoopbackAddress == true`), throw `IOException` if either `hopUrl.host` OR resolved `peerAddress` hits loopback, RFC1918 (`isSiteLocalAddress`), link-local (`isLinkLocalAddress`), any-local (`isAnyLocalAddress`), CGNAT (`100.64.0.0/10`), or IPv6 ULA (`fc00::/7`).
- **Authentication, `403` Failures, 14-Day Re-Auth & Write Token**:
  - `POST <base>/accounts/ClientLogin` with `FormBody` (`Email`, `Passwd`, `service=reader`, `output=json`).
  - Handle BOTH HTTP `401` and HTTP **`403`** (e.g., Google Reader / FreshRSS / BazQux `Error=BadAuthentication` on bad credentials): parse optional `Error=...` from JSON or `key=value` text, return `AuthVerificationResult.Failure(...)` on interactive verification, or throw `BackendException.Unauthorized` during background re-login.
  - Parse `Auth` token supporting **both** JSON (`GReaderClientLoginJson`) and `key=value` newline text (`Auth=...`).
  - Attach `Authorization: GoogleLogin auth=<authToken>` strictly same-origin (`targetUrl.scheme == base.scheme && targetUrl.host.equals(base.host, ignoreCase = true) && targetUrl.port == base.port`).
  - **Transparent `401` Re-Login (`ClientLogin` Expiry — e.g. BazQux 14-day token TTL)**:
    - Under a per-`AccountId` auth mutex, if **any** GReader call (`syncFeed`, `loadMoreFeedHistory`, `bulkSetSeen`, `setFavorite`, `fetchArticleHtml`, or `GET /token`) returns HTTP `401`, perform **1x transparent `POST /accounts/ClientLogin`** using stored `username` + `password`, persist the updated `authToken` via `credentialsUpdater.updateCredentials(account.id, ...)` (`AccountStore`), and retry the failed call **1x**. Only if that fresh `ClientLogin` itself fails `401`/`403` do we throw `BackendException.Unauthorized` (`needsReauth = true`).
  - Write action token:
    - `GET <base>/reader/api/0/token` → trimmed token string, cached in-memory per `AccountId` with `15 min` TTL (`900_000L` ms).
    - Every `POST /reader/api/0/edit-tag` sends `T=<writeToken>`.
    - If `edit-tag` receives HTTP `400`/`401` OR header `X-Reader-Google-Bad-Token: true`, evict cached `T`, refresh `/token` **1x** (triggering the transparent `ClientLogin` retry above if `/token` returns `401`), and retry `edit-tag` **1x**.
- **ID Normalization (`GReaderIdCodec`)**:
  - Canonicalize every ID from `/stream/items/ids`, `/stream/items/contents`, and `edit-tag` so decimal/hex mismatches across FreshRSS, Miniflux, BazQux, and The Old Reader never corrupt IDs:
    1. Strip `"tag:google.com,2005:reader/item/"` prefix if present (trim whitespace) to inspect `body`.
    2. Check **hex formats BEFORE decimal regex** so all-digit 16-char/24-char hex strings (e.g., `"0000000000012345"`) are never misparsed as base-10!
       - 24-char hex (`^[0-9a-fA-F]{24}$` — e.g. The Old Reader): keep 24-char lowercase verbatim → `"tag:google.com,2005:reader/item/${body.lowercase()}"`.
       - 16-char hex starting with `0` OR containing `[a-fA-F]` (`^0[0-9a-fA-F]{15}$|^(?=.*[a-fA-F])[0-9a-fA-F]{16}$`): keep 16-char lowercase verbatim → `"tag:google.com,2005:reader/item/${body.lowercase()}"`.
    3. Signed or unsigned 64-bit decimal (`^-?\d+$`): parse via `body.toLongOrNull() ?: body.toULongOrNull()?.toLong()`, convert to 16-char lowercase zero-padded unsigned hex (`java.lang.Long.toHexString(value).padStart(16, '0')`) → `"tag:google.com,2005:reader/item/$hex16"`.
    4. Short hex containing `a-f` (`^(?=.*[a-fA-F])[0-9a-fA-F]{1,15}$`): left-pad with `'0'` to 16 chars lowercase; fallback: `"tag:google.com,2005:reader/item/${body.lowercase()}"`.
- **Feed Sync (`syncFeed`), `loadMoreFeedHistory` & `fetchArticleHtml`**:
  1. `GET <base>/reader/api/0/subscription/list?output=json` (`GReaderSubscriptionListDto`):
     - Map `streamId` (`sub.id`) → `NormalizedFeed(feedId = sub.id, title = sub.title, homeUrl = sanitizeHttpUrl(sub.htmlUrl), iconUrl = resolveRelativeOrHttpUrl(sub.iconUrl, baseHttpUrl))`.
  2. `GET <base>/reader/api/0/stream/items/ids` (`GReaderItemIdsResponseDto`):
     - Unread IDs: `s=user/-/state/com.google/reading-list&xt=user/-/state/com.google/read&n=1000&output=json` (paginating `c=<continuation>`, max 10 pages = 10k IDs).
     - Starred IDs: `s=user/-/state/com.google/starred&n=1000&output=json` (max 5 pages).
     - Recent Read IDs (bootstrap / full-sync 30d window, or incremental `ot=<lastWatermarkSec - 120>`): `s=user/-/state/com.google/read&n=1000&ot=<epochSeconds>&output=json` (max 3 pages on initial bootstrap; store continuation cursor as `historyCursor` for `loadMoreFeedHistory`).
  3. `POST <base>/reader/api/0/stream/items/contents?output=json` (`GReaderStreamContentsDto`):
     - Fetch contents for missing/updated canonical IDs (chunked `<= 100` `i=<canonicalId>` form params; fallback to `GET` in chunks of `<= 50` if server responds `405`).
     - Map each `GReaderItemDto`:
       - `isSeen = categories.any { it.endsWith("/state/com.google/read") }` (cross-checked with unread ID set)
       - `isFavorite = categories.any { it.endsWith("/state/com.google/starred") }` (cross-checked with starred ID set)
       - `publishedAtMs`: `published * 1000L` (or `crawlTimeMsec?.toLongOrNull()` / `timestampUsec?.toLongOrNull()?.div(1000L)`)
       - `htmlContent = item.content?.content ?: item.summary?.content`
       - `isFullTextContent = false`
       - `sourceUrl = sanitizeHttpUrl(canonical?.firstOrNull()?.href ?: alternate?.firstOrNull()?.href)`
       - `sourceName = sub?.title ?: item.origin?.title`
       - `feedId = item.origin?.streamId`, `feedHomeUrl = sub?.homeUrl ?: sanitizeHttpUrl(item.origin?.htmlUrl)`, `sourceIconUrl = sub?.iconUrl`
  4. `loadMoreFeedHistory(account, cursor)`:
     - Fetch `GET <base>/reader/api/0/stream/items/ids?s=user/-/state/com.google/read&n=1000&c=${URLEncoder}&output=json` -> resolve contents via `POST /stream/items/contents` (`405` `GET` fallback), cross-check `categories` for `starred`, return `HistoryPageResult(documents, nextCursor = idsResp.continuation, historyExhausted = idsResp.continuation.isNullOrBlank())`.
  5. `fetchArticleHtml(account, remoteId)`:
     - Canonicalize `remoteId` via `GReaderIdCodec`, call `POST <base>/reader/api/0/stream/items/contents?output=json` with single `i=<canonicalId>` (`405` `GET` fallback), and extract `NormalizedArticleHtml` from first item (`item.content?.content ?: item.summary?.content`; returns `null` if empty).
- **Feed Writes (`bulkSetSeen`, `setFavorite`)**:
  - `POST <base>/reader/api/0/edit-tag` with `T=<writeToken>`, chunked `i=<canonicalId>` (`<= 100` per call):
    - Mark seen: `a=user/-/state/com.google/read`
    - Mark unseen: `r=user/-/state/com.google/read`
    - Favorite: `a=user/-/state/com.google/starred`
    - Unfavorite: `r=user/-/state/com.google/starred`
  - **Plain-Text Response Handling**: `edit-tag` returns HTTP `200` with plain-text body `"OK"` (NOT JSON!). Verify HTTP `2xx` + non-error plain body (accepting trimmed `"OK"` or empty `200`) and do **not** pass to `SharedJson`; on permanent `4xx` (non-401/400-bad-token), handle/split chunk cleanly so one bad item ID doesn't stall the outbox forever.

---

## 8. Stage 3 — Favicon Display Specification

The finalized, implementation-grade design lives in **[`stage3-favicons.md`](./stage3-favicons.md)**. All required Room columns (`providerId`, `accountId`, `tabSlot`, `kind`, `location`, `sourceName`, `sourceUrl`, `feedId`, `feedHomeUrl`, `sourceIconUrl`) are already populated in `ReaderDatabase` `v8`, so Stage 3 remains wholly inside `reader/app` with **zero Room migration, zero `:core-eink` changes (`podcasts/` unaffected), and zero `:reader-backends` edits**.

1. **Fallback Chain & Security Guards (`FaviconKeyResolver`)**:
   - Applies to `DocumentKinds.ARTICLE` rows across `Feed`, `Later`, and `Archive` (`DocumentKinds.BOOK` excluded). Favicons are always on with **zero `SettingsScreen.kt` changes**.
   - Resolution order: **(1) Native `doc.sourceIconUrl`** (`includeAccountAuthIfSameOrigin = (providerId == ProviderType.GREADER.id)`) → **(2) Google `s2/favicons` lookup** (`https://www.google.com/s2/favicons?domain=<host>&sz=64` via `FaviconSource.GoogleFaviconHost` with `"gfav:<host>"` key from `feedHomeUrl` host then `sourceUrl` host; single lookup, skipping private/LAN/IP/single-label/reserved hosts via `isLocalOrPrivateHost` + IDN/DNS validation and `*.readwise.io` on Readwise docs) → **(3) Deterministic `Canvas` monogram** (first uppercase alphanumeric from `sourceName` or host, with a minimal geometric fallback glyph).
   - **Google Default-Globe Filter**: A single-flight lazy probe against `https://www.google.com/s2/favicons?domain=nxdomain.invalid&sz=64` caches Google's generic placeholder SHA-256 and check timestamp in `AppPreferences` (`google_default_favicon_sha256` / `google_default_favicon_checked_at_ms`, `30d` TTL) so missing-site placeholders fall through to monograms.
2. **Pure-Kotlin Decode, Caching & Network Policy (`IcoDecoder`, `FaviconCacheRepository`)**:
   - **`IcoDecoder`**: Parses multi-entry `.ico` containers (selecting optimal entry near `64 × 64 px`, handling embedded PNGs and `1/4/8/24/32`-bit BMP DIBs + `AND` masks) before `BitmapFactory`.
   - **Cache**: Lossless `Bitmap.CompressFormat.PNG` (`64 × 64 px` max) under `filesDir/favicons/` via `SafeKey`: `.mono.png` (`MonochromeLuminanceConverter`, `RGB_565`) for E-Ink and `.color_icon.png` (`ARGB_8888`) for Non-E-Ink, backed by a `1 MB` `BoundedMemoryCache` storing `FaviconBitmap(bitmap, needsLightPlateOnDark)` (with off-Main dark transparent glyph detection) and a `1,000`-file disk LRU cap with monotonic `writeEpoch` orphan pruning and `StorageStats.faviconBytes`.
   - **Wi-Fi-only exempt & `0 Hz` discipline**: `wifiOnlyDownloads` never blocks favicons; network fetches gate only on `networkMonitor.networkStateFlow.value.isConnected` and offline/network errors never write `.fail` markers (only permanent protocol errors such as HTTP `400`/`403`/`404`/`410`/`413`, Google default-globe matches, or corrupt/oversized payloads write `24h` `.fail` markers). Visible pages prefetch on `Lifecycle.State.RESUMED` + `isScreenInteractive` in one page-batched UI revision, alongside non-blocking bounded sync-time prefetch outside `SyncCoordinator` mutexes and zero `Application.onCreate()` blocking.
3. **Placement & Theme Contrast (`HomeFaviconBadge.kt`, `HomeArticleRows.kt`)**:
   - Inline `18.dp × 18.dp` slot as the first child of `ArticleRow`'s metadata `Row`, honoring `HomeLayoutMetrics.kt` (`computeArticleMetaRowHeightDp` `max(17sp, 18dp)`, `computeArticleMinSlotDp` `37sp + metaRowDp + 8dp`, and `37sp`/`57sp`/`74sp + metaRowDp` bands).
   - **Never photo-invert** favicons: all loaded bitmaps in E-Ink Day/Night, Non-E-Ink Light, and Non-E-Ink Dark (`!needsLightPlateOnDark`) render unmasked with `RectangleShape` + `ContentScale.Fit` (`plateColor = null`, `borderColor = null`, `insetDp = 0.dp`; E-Ink `.mono.png` already composites transparency over `#FFFFFF`). Only Non-E-Ink Dark themes when `needsLightPlateOnDark == true` apply a `RoundedCornerShape(4.dp)` `DayEInkColors.background` (`#FFFFFF`) backing with `2.dp` inset + `ContentScale.Fit` (zero border or shadow); monograms use `RoundedCornerShape(4.dp)` in Non-E-Ink and `RectangleShape` in E-Ink.

---

## 9. Verification & Test Plan

### 9.1 Stage 1 Test Matrix & Existing `:app` Test Migration Checklist

#### Existing `:app` Test Migration Checklist (Required in Stage 1)

Because Stage 1 removes/refactors `ReadwiseApi`, `AuthStore`, `ReaderApiDocument`, `AppRoute.Login`, and unconditional `READER_SETTINGS_*` assumptions, update these existing `:app` test files alongside the new suites:

1. `reader/app/src/test/kotlin/com/epod/reader/testutil/ReaderTestFakes.kt` — Replace `FakeReadwiseApi` / `FakeAuthStore` with `FakeAccountStore`, `FakeFeedBackend`, `FakeLaterBackend`, `FakeBooksBackend`, `FakeAssetDownloader`, `FakeBackendRegistry`, and `NormalizedDocument` / `NormalizedBook` builders.
2. `reader/app/src/test/kotlin/com/epod/reader/api/ReadwiseApiAndMcpTest.kt` — Migrate OkHttp Readwise REST + MCP (`Mcp-Session-Id`) transport tests into `:reader-backends` (`ReadwiseBackendTest`), keeping any surviving `:app` adapter checks green.
3. `reader/app/src/test/kotlin/com/epod/reader/engine/HtmlAndEpubParserTest.kt` — Migrate `EpubRemoteOpfSniffer` test wiring off `ReadwiseReaderApiClient` onto `AssetDownloader`.
4. `reader/app/src/test/kotlin/com/epod/reader/data/CatalogReconcilerAndOutboxTest.kt` — Port fixtures from `ReaderApiDocument` / `ReadwiseBook` / `ReadwiseTags` to `NormalizedDocument` / `NormalizedBook` and add cross-tab `MOVE_TO_LATER` guard, `isFullTextFetched` preservation, legacy `@JsonNames("readwiseBookId")` + `SetFavoriteMutationPayload.fallbackTags` deserialization, and `SyncOutboxProcessor` `401` short-circuit assertions.
5. `reader/app/src/test/kotlin/com/epod/reader/data/ReadingSessionAndSyncTest.kt` — Replace `authStore.clear()` / `authStore.saveToken(...)` calls with `AccountStore` / `BackendRegistry` harnesses; cover `CompletedBookSession` / `PersistedBookSession` `@JsonNames("readwiseBookId")`, `FeedSyncJobService` awaiting `isCoreReadyFlow.first { it }`, and `booksCapabilities.supportsReadingSessions == false` gating.
6. `reader/app/src/test/kotlin/com/epod/reader/ui/ReaderViewModelTest.kt` — Replace `authStore.isLoggedIn` / `currentToken` / `AppRoute.Login` tests with per-tab `AccountStore` & `AppRoute.Accounts` / `AppRoute.ConnectSource` flows; add volume-key no-op on unconfigured tabs, Readwise rotated-token vs new-account prompt, `AccountsScreen` `"Login to another ... account"`, and `settingsVerticalRhythm_capsSpacingOnLargeScreensAndFits480x800SingleScreen` for both `showPostToFeed = true` (`310f / 10`) and `false` (`274f / 9`).
7. `reader/app/src/test/kotlin/com/epod/reader/data/FeedSyncSchedulerTest.kt` & `ReaderDatabaseSqliteTest.kt` — Cover multi-tab `hasAnyConfiguredTab()` scheduling + `MIGRATION_7_8` `sync_outbox` orphaned-row `CASE WHEN mutationType` fallback (`MARK_SEEN`→`FEED`, `FINISH_BOOK`/`SET_BOOK_STATUS`→`BOOKS`, etc.) and `OutboxDao.getByDocIds`.

#### Stage 1 Assertions

| Area | Test Suite / Class | Assertions |
|---|---|---|
| **`:reader-backends` Auth & Store** | `AccountStoreTest` | Multi-account CRUD, per-tab bindings (`FEED`/`LATER`/`BOOKS`), `needsReauth` flag toggling, legacy Readwise token one-time migration (token present, token absent, mismatched `sessionOwnerTokenHash` wipe, clearing `hasCompletedTagsBackfill`, `tokenSha256` populated, zero plaintext fallback) |
| **`:reader-backends` Readwise** | `ReadwiseBackendTest` (`MockWebServer`) | Parity for Feed/Later/Archive/Books/MCP (`Mcp-Session-Id` 400/404 retry), `"favorites"` tag preservation without clobbering existing tags (including `knownOpaqueTagsJson`), 24h partial-snapshot `authoritativeLocations = {LATER}` (`ARCHIVE` preserved), shared `RateLimitExecutor` `429` cooldown, S3 pre-signed URL no-auth + 1x refresh, `Range` OPF sniff |
| **Room v7 → v8 Migration** | `ReaderDatabaseSqliteTest` (`JdbcSupportSQLiteOpenHelper`) | Pre-populate v7 DB (`reader_documents`, `sync_outbox` including orphaned rows whose `reader_documents` row was already purged, `FEED`/`LATER`/`BOOKS`, `save_url:...`), run `MIGRATION_7_8`, assert zero data loss, accurate `tabSlot` backfill (`CASE WHEN mutationType` fallback for orphans), `remoteId = id`, `accountId = 'readwise_legacy'`, `isFullTextFetched = 1`, API 28 SQLite 3.22 compatibility (no `RENAME COLUMN`) |
| **Tab Isolation, Outbox & Concurrency** | `SyncCoordinatorMultiTabTest`, `FeedSyncSchedulerTest`, `CatalogReconcilerAndOutboxTest` | • `FEED` 401 sets `needsReauth` on `FEED` only; `LATER` and `BOOKS` still sync and keep offline files<br>• `SyncOutboxProcessor` `401`/`Unauthorized` sets `needsReauth`, increments **0** `attemptCount`s, drops **0** outbox rows<br>• Mid-sync `disconnectTab(FEED)` increments `tabEpoch[FEED]`: in-flight `FEED` sync cannot resurrect rows/files; `LATER`/`BOOKS` rows/files/outbox untouched<br>• Cross-tab `MOVE_TO_LATER`: pending `LATER` outbox / `tabSlot == LATER` row blocks incoming `FEED` reconcile from yanking doc back into `FEED`; `FEED` prune never deletes `LATER` HTML/images<br>• Legacy v7 outbox (`readwiseBookId`, `fallbackTags: [...]`) & `PersistedBookSession` deserialize cleanly<br>• `FeedSyncJobService` awaits `isCoreReadyFlow.first { it }` before checking `hasAnyConfiguredTab()`<br>• `disconnectTab(BOOKS)` clears `lastReadBookId` + `persistedBookSessionJson` without touching `FEED`/`LATER`<br>• Pure boolean `isFavorite` outbox & `FavoriteMutationQueue` |
| **Cross-Tab Save to Later** | `SaveToLaterFlowTest` + `ReaderViewModelTest` | • Later unconfigured + `ClockGlyph` or `ReaderLinkActionSheet` → shows toast `"Connect a Later source in the Later tab to save articles."` above bottom overlay, keeps `activeDoc.location == FEED`, and enqueues 0 outbox rows<br>• Same-account Readwise → `MOVE_TO_LATER` + `MARK_SEEN` in `LATER` outbox (in-place)<br>• Cross-backend (`GReader` Feed → `Readwise` Later) → `SAVE_URL_TO_LATER` in `LATER` outbox + marks `FEED` doc seen while keeping `activeDoc.location == FEED`; `saveExternalUrlToLater` matches `LATER` URLs strictly within `accountId == laterAccount.id` |
| **Onboarding, Accounts & `:core-eink`** | `ReaderViewModelTest`, `EInkSettingsScaffoldTest` | • Launches directly on `AppRoute.Home` (no `AppRoute.Login`)<br>• Unconfigured tab hides filter toggles/page counter, volume keys no-op, keeps Settings gear + Bottom Tab Bar, shows `Use <Source>` when signed in vs `Login to <Source>`<br>• `ConnectSourceScreen` back navigation (`returnToAccounts`), `AutofillManager.commit()` on exit, locked identity fields on re-auth, Readwise mismatched-token `"Same Account (Rotated Token)"` vs `"Different Account (Start Fresh)"` prompt, `OutputTransformation` password masking + `Show`/`Hide`<br>• `AccountsScreen` `"Connect"` picker includes `"Login to another <Provider> account"`<br>• `HomeScreen` shows inline error/`Re-sign in` banner even when cached items exist; zero hardcoded `"Readwise"` strings<br>• `POST TO FEED` hidden & session tracking skipped when `booksCapabilities.supportsReadingSessions == false`; `SettingsScreen` rhythm fits `<= 413f` on Kompakt 3-button nav for both `showPostToFeed = true/false`<br>• `podcasts/SettingsScreen` compiles & `EInkSettingsScaffoldTest` passes unchanged with `onOpenAccounts = null` |
| **Kompakt Viewports** | `@Preview` / layout unit tests | `UnconfiguredTabOnboarding`, `AccountsScreen`, `ConnectSourceScreen`, `ReaderBottomOverlayBar` (6 icons with `8.dp` spacing `<= 320.dp`), and `EInkToastBanner` 2-line wrap fit `320 × 533 dp` cleanly |

### 9.2 Stage 2 Test Matrix

| Area | Test Suite / Class | Assertions |
|---|---|---|
| **Feedbin v2 Protocol** | `FeedbinBackendTest` (`MockWebServer`) | • Basic Auth verify (`200` vs `401`), same-origin header guard (including parsed `Link rel="next"` pagination URLs), `Content-Type: application/json; charset=utf-8` enforced on ALL `POST`/`DELETE` calls<br>• Subscriptions custom title + `icons.json` matching → `feedId`/`feedHomeUrl`/`sourceIconUrl`; `fetchArticleHtml` returns entry HTML<br>• `entries.json` `since` + `Link rel="next"` + `unreadIds.sortedDescending()` + `ids` chunked `<=100`<br>• Writes chunked `<=1000` (`unread_entries`, `starred_entries`), `DELETE` array diff maps omitted IDs to `permanentFailedRemoteIds`<br>• Pages `POST /v2/pages.json` persists account-level `pagesFeedId` via `AccountExtrasReader` (`FEED` excludes it even when `FEED` & `LATER` run independently), `422` → `PermanentProtocol`; `Later` fetches `/v2/subscriptions.json` to filter `unreadIds`, `GET /v2/feeds/{id}.json` `404`/`403` skips deleted RSS candidate cleanly, `LaterBackend.bulkSetSeen` is a strict no-op, handles 0 pages cleanly, Later=`unread` / Archive=`read`<br>• Manual `fetchFullArticleHtml`: **zero `Authorization` header** sent to `extracted_content_url`, 1x refresh via `/v2/entries/{id}.json?mode=extended` on `403`/`404`/`410`, offline/failure fallback keeps RSS HTML intact |
| **Google Reader Protocol** | `GReaderBackendTest` (`MockWebServer`), `StrictTransportGuardInterceptorTest` | • URL normalization for `FreshRSS` (`/api/greader.php`), `BazQux` (`https://bazqux.com`), `Miniflux`, `The Old Reader`, `Custom`; HTTPS required on public hosts; local LAN HTTP allowed<br>• Network-level `StrictTransportGuardInterceptor` checking `call().request().url`, `request().url`, and `connection().route().socketAddress.address`: with `allowLoopbackHttpForTest = false`, blocks non-local `http://`, blocks `https -> http` redirect downgrade, and blocks DNS-rebinding/SSRF redirects to loopback or RFC1918; with `allowLoopbackHttpForTest = true`, `MockWebServer` integration tests run against `127.0.0.1`<br>• `ClientLogin` JSON + `Auth=` text fallback, HTTP `403` (`Error=BadAuthentication`) credential rejection; `Authorization: GoogleLogin auth=...` same-origin guard; `createGReaderProvider(..., credentialsUpdater)` persists updated `authToken` on transparent 1x `ClientLogin` re-auth across `401` on sync/`loadMoreFeedHistory`/`fetchArticleHtml`/writes/token before marking `needsReauth`<br>• `token` TTL + 1x refresh on `400`/`401`/`X-Reader-Google-Bad-Token: true`; `edit-tag` parses plain-text `"OK"` without JSON failure<br>• `GReaderIdCodec` preserves 24-hex and all-digit 16-hex (`0000000000012345`) without base-10 mangling, normalizes signed/unsigned 64-bit decimal (`> Long.MAX_VALUE`), and maps cleanly via `SafeKey`<br>• `subscription/list` relative `iconUrl` resolution, `stream/items/ids`, `loadMoreFeedHistory`, `fetchArticleHtml`, `POST stream/items/contents` (+ `405` `GET` fallback) |
| **Full-Text Upgrade & Partitioned RSS Eviction E2E** | `ContentDownloadManagerTest`, `SyncCoordinatorMultiTabTest`, `ReaderViewModelTest` | Sync caches RSS HTML offline (`isFullTextFetched = false`, zero eager image storm) under partitioned `MAX_CACHED_RSS_FEED_HTML_DOCS = 500` budget without evicting `ARCHIVE`/`BOOKS`; tapping `"Fetch Full Article"` overwrites `.html`, sets `isFullTextFetched = true`, reloads `PageLayoutEngine`, hides button; **subsequent sync with `!remote.isFullTextContent` never clears `isFullTextFetched` or overwrites fetched full-text HTML with RSS excerpt**; failure leaves cached RSS HTML untouched |

### 9.3 Required Verification Commands

Run after every Stage (passing toolchain paths explicitly):

```bash
# 1. Docs & Kotlin 1:1 module-map parity + Settings EInkDivider guard
./scripts/check-docs.sh

# 2. core-eink unit tests & lint
cd core-eink && JAVA_HOME=/tmp/android-toolchain/jdk17 ANDROID_HOME=/tmp/android-toolchain/android-sdk PATH="/tmp/android-toolchain/jdk17/bin:$PATH" ./gradlew testDebugUnitTest lintDebug

# 3. reader (:reader-backends JVM tests + :app unit tests + lint + release build dry-run)
cd reader && JAVA_HOME=/tmp/android-toolchain/jdk17 ANDROID_HOME=/tmp/android-toolchain/android-sdk PATH="/tmp/android-toolchain/jdk17/bin:$PATH" ./gradlew :reader-backends:test testDebugUnitTest lintDebug assembleRelease

# 4. podcasts regression check (ensures :core-eink changes stay 100% compatible)
cd podcasts && JAVA_HOME=/tmp/android-toolchain/jdk17 ANDROID_HOME=/tmp/android-toolchain/android-sdk PATH="/tmp/android-toolchain/jdk17/bin:$PATH" ./gradlew testDebugUnitTest lintDebug
```
