> **SHIPPED / Historical Spec**: Implemented and superseded by [reader/AGENTS.md](../AGENTS.md) (Room is now v9). Kept for historical design context.

# Stage 3: Source Favicon Display & Caching Specification

**Target Codebase:** `epod-apps/reader` (inspected at commit `d9f6bc5`)  
**Target Hardware:** Mudita Kompakt (`480 × 800 px`, `240 dpi` / `320 × 533 dp`, MuditaOS K / API 31, zero GMS) + Non-E-Ink phone/tablet/foldable layouts (`minSdk = 28`, `compileSdk = 34`, Java 17)  
**Parent Spec:** [multi-backend-architecture.md](./multi-backend-architecture.md)

---

## 1. Overview, User Decisions & Non-Negotiable Invariants

Stages 1–2 populated `feedId`, `feedHomeUrl`, and `sourceIconUrl` on `NormalizedDocument` (`NormalizedContentModels.kt`) and `ReaderDocumentEntity` (`ReaderDatabase.kt` v8), plus `BackendCapabilities.supportsFavicons` across `ReadwiseBackend`, `FeedbinBackend`, and `GReaderBackend`. Stage 3 completes source favicon resolution, decoding/transcoding, caching, sync prefetch, and E-Ink/Non-E-Ink row rendering.

### 1.1 Confirmed Product & Architectural Decisions

1. **3-Tier Resolution Chain (No HTML Scraping)**:
   `Tier 1: Native API Favicon (doc.sourceIconUrl)` → `Tier 2: Google s2/favicons Lookup (https://www.google.com/s2/favicons?domain=<host>&sz=64, default-globe filtered)` → `Tier 3: Generated Monogram`.
   - Do **not** fetch site HTML (`<link rel="icon">`) or blindly probe `/favicon.ico`.
2. **Google Default-Globe Filter**:
   Google `s2/favicons` returns HTTP `200` with a generic gray globe icon for unknown/missing domains. Filter it via a self-healing lazy probe against `https://www.google.com/s2/favicons?domain=nxdomain.invalid&sz=64`, persisting its raw response SHA-256 and check timestamp in `AppPreferences` with a `30`-day TTL.
3. **Wi-Fi Only Exempt**:
   `AppPreferences.wifiOnlyDownloadsFlow` does **not** gate favicons—neither visible-page lazy fetches nor sync-time bounded prefetch. Gate all favicon network fetches strictly on `networkMonitor.networkStateFlow.value.isConnected` (`networkMonitor.isOnline`). Offline and transient network failures must **never** write disk `.fail` markers.
4. **No Settings Toggle**:
   Favicons are always enabled for `DocumentKinds.ARTICLE` rows across `Feed`, `Later`, and `Archive` (`DocumentKinds.BOOK` is excluded). Make **zero** changes to `SettingsScreen.kt` so Mudita Kompakt's single-screen vertical rhythm stays untouched.
5. **Module Boundary**:
   Keep 100% of Stage 3 implementation inside `reader/app/`:
   - **Zero Room schema migration** (`ReaderDatabase` remains `version = 8`; `ReaderDocumentDao` queries require zero changes).
   - **Zero `:core-eink` edits** (`podcasts/` remains untouched).
   - **Zero `:reader-backends` edits** (`isLocalOrPrivateHost`, `sha256Hex`, `PlainTextSanitizer.sanitizeHttpUrl`, `AccountStore.isLocalOriginAllowed`, and `OkHttpAssetDownloader(callFactory, readwiseBaseUrl, feedbinBaseUrl, ioDispatcher)` with same-origin auth and `StrictTransportGuardInterceptor` are already `public`).

### 1.2 Hardware, Theme, Lifecycle & Tooling Invariants

1. **Kompakt Row-Height Invariance (`320 × 533 dp`)**:
   - `HomeArticleRows.kt` places the `18.dp × 18.dp` `HomeFaviconBadge` as the first child of the `ArticleRow` metadata `Row`.
   - `HomeLayoutMetrics.kt` computes `computeArticleMetaRowHeightDp(fontScale)` (`max(17sp, 18dp)`), `computeArticleMinSlotDp(fontScale)` (`37sp + metaRowDp + 8dp`), and `computeArticleItemsPerPage` / `computeArticleRowLayout` / `computeAdaptiveArticleRowsPerPage` (`37sp + metaRowDp`, `57sp + metaRowDp`, and `74sp + metaRowDp` bands) while keeping Kompakt's `320 × 533 dp` row budget intact.
2. **Strict Palette & Night-Mode Invariance**:
   - Zero `androidx.compose.material*` or `AppCompat` dependencies; build exclusively with `androidx.compose.foundation` (`Box`, `Row`, `Image`, `Canvas`, `BasicText`).
   - Support all 8 runtime palettes from `core-eink/.../EInkTheme.kt`:
     - E-Ink (`nonEInkMode = false`): `DayEInkColors` (`#FFFFFF`/`#000000`) and `NightEInkColors` (`#000000`/`#FFFFFF`). Zero gray fills, gray borders, gradients, or shadows.
     - Non-E-Ink (`nonEInkMode = true`): `LightColorTheme` (`WHITE`, `LIGHT_GRAY`, `SEPIA`) and `DarkColorTheme` (`BLACK`, `DARK_GRAY`, `NAVY`).
   - **Never photo-invert favicons** in Night Mode or Dark themes.
3. **Zero Motion, Ripples & E-Ink Anti-Flicker**:
   - Zero animations, crossfades, shimmers, or loading spinners (`ArticleRow` shows the deterministic monogram immediately until the page batch finishes).
   - `ArticleRowPage` batches missing icons for the visible page into a **single** state update (`<= 1` E-Ink refresh on cold miss, `0` when cached).
4. **0 Hz Screen-Off & Non-Blocking Cold Start**:
   - Gate UI icon loading in `ArticleRowPage` and `ScrollableArticleRow` on `isScreenInteractive` (`rememberIsScreenInteractive()`) and `Lifecycle.State.RESUMED` (`repeatOnLifecycle`).
   - Keep `ReaderApplication.onCreate()` non-blocking. In `AppContainer.prewarmAsync()`, only create `File(appContext.filesDir, "favicons").mkdirs()` alongside `covers/`—**never** run the Google default-globe probe, decode bitmaps, or walk `favicons/` on startup.
5. **`reader/AGENTS.md` `6,000`-Byte Hard Limit (`main` + `test` 1:1 Parity)**:
   - At `d9f6bc5`, `reader/AGENTS.md` is **`5,939 / 6,000` bytes** (`61` bytes remaining) and `scripts/check-docs.sh` checks `MAX_AGENTS_BYTES = 6000` **plus** 1:1 Kotlin module-map parity for **both** `reader/app/src/main/kotlin` and `reader/app/src/test/kotlin`. Mapping Stage 3's 5 main `.kt` files + 7 test `.kt` files will require reclaiming `~350+` bytes of existing prose in `reader/AGENTS.md` in place before verifying `./scripts/check-docs.sh`.

---

## 2. Resolution Chain, Host Normalization & Security/Privacy Guards (`FaviconKeyResolver`)

Create `reader/app/src/main/kotlin/com/epod/reader/data/FaviconKeyResolver.kt` containing pure-Kotlin key, source, host, and monogram resolution with zero Android dependencies.

### 2.1 Scope & Data Contracts

Favicons apply strictly when `doc.kind == DocumentKinds.ARTICLE` (`Feed`, `Later`, `Archive`). Never resolve or fetch favicons for `DocumentKinds.BOOK`.

```kotlin
package com.epod.reader.data

object FaviconKeyResolver {
    const val DEFAULT_GOOGLE_FAVICON_BASE_URL = "https://www.google.com"

    fun resolve(doc: ReaderDocumentEntity): FaviconSpec
    fun resolveMonogram(doc: ReaderDocumentEntity): FaviconMonogram
    fun extractAllActiveSafeStems(docs: Iterable<ReaderDocumentEntity>): Set<String>
}

sealed interface FaviconSource {
    val cacheKey: String

    data class RemoteUrl(
        val url: String,
        override val cacheKey: String,
        val accountId: String? = null,
        val includeAccountAuthIfSameOrigin: Boolean = false,
        val isLocalOrPrivateOrigin: Boolean = false,
    ) : FaviconSource

    data class GoogleFaviconHost(
        val asciiHost: String,
        override val cacheKey: String,
    ) : FaviconSource {
        fun buildUrl(googleBaseUrl: String = FaviconKeyResolver.DEFAULT_GOOGLE_FAVICON_BASE_URL): String =
            "${googleBaseUrl.trimEnd('/')}/s2/favicons?domain=$asciiHost&sz=${FaviconImageTranscoder.FAVICON_TARGET_SIZE_PX}"
    }
}

data class FaviconMonogram(
    val letter: Char?, // Uppercase 'A'..'Z' or '0'..'9', or null for Canvas feed/article glyph
)

data class FaviconSpec(
    val tier1: FaviconSource.RemoteUrl?,
    val tier2: FaviconSource.GoogleFaviconHost?,
    val monogram: FaviconMonogram,
) {
    /** Every disk/RAM cache key that may hold cached pixels or a .fail marker for this document. */
    val orderedCacheKeys: List<String> = buildList(2) {
        if (tier1 != null) add(tier1.cacheKey)
        if (tier2 != null) add(tier2.cacheKey)
    }

    /** Deterministic lookup key for page-batch state memoization. */
    val stableBatchKey: String = buildString {
        append(tier1?.cacheKey ?: "_")
        append('|')
        append(tier2?.cacheKey ?: "_")
    }
}
```

### 2.2 Tier 1: Native API Favicon (`doc.sourceIconUrl`)

How `d9f6bc5` populates `doc.sourceIconUrl`:
- **Feedbin**: `FeedbinBackend` resolves `GET /v2/icons.json` against `site_url`/`feed_url`/`entry.url` into `sourceIconUrl` (public HTTPS URLs).
- **Google Reader**: `GReaderBackend` resolves `sub.iconUrl` via `resolveExternalHttpUrl(sub.iconUrl, baseServerUrl)` (may be external HTTPS or same-origin relative path resolved to the user's server—including local LAN `http://` or `https://`).
- **Readwise**: `ReadwiseBackend` currently leaves `sourceIconUrl = null` and `feedHomeUrl = null` (so Readwise falls cleanly to Tier 2 via `doc.sourceUrl`).

`FaviconKeyResolver.resolveTier1(doc)` rules:
1. Run `PlainTextSanitizer.sanitizeHttpUrl(doc.sourceIconUrl)` and parse with `toHttpUrlOrNull()`. Reject `null`, blank hosts, or non-`http`/`https` schemes (`file:`, `data:`, `javascript:`, `content:`).
2. **Userinfo Guard**: Reject URLs containing embedded userinfo (`if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null`) so credentials are never embedded in icon requests or `cacheKey`s.
3. Strip any `#fragment` (`parsed.newBuilder().fragment(null).build().toString()`), preserving query parameters (many icon URLs use `?v=...` or `?s=64`).
4. **SSRF & Cleartext Guard**:
   - Check `isLocal = isLocalOrPrivateHost(parsed.host)` (`com.epod.reader.backends.common.isLocalOrPrivateHost` — top-level function in `HashUtils.kt`).
   - If `parsed.scheme == "http"`: allow **only** when `doc.providerId == ProviderType.GREADER.id && isLocal` (note `StrictTransportGuardInterceptor` unconditionally blocks public `http://`).
   - If `isLocal` is `true` and `doc.providerId != ProviderType.GREADER.id`: reject Tier 1 (prevents RSS metadata from Readwise/Feedbin probing LAN/loopback IPs).
   - Inside `FaviconCacheRepository` before any network call for `tier1`:
     - Look up `val account = tier1.accountId?.let { accountStore.accountFor(AccountId(it)) }`.
     - If `tier1.includeAccountAuthIfSameOrigin && (account == null || account.provider != ProviderType.GREADER)`: skip Tier 1 cleanly (never send unauthenticated requests after account disconnect/removal).
     - If `tier1.isLocalOrPrivateOrigin`: parse `tier1.url` and `accountOrigin = (account?.credentials as? AuthCredentials.GReaderAuth)?.serverBaseUrl?.toHttpUrlOrNull()`, and require **both** exact same-origin match (`scheme == accountOrigin.scheme && host.equals(accountOrigin.host, ignoreCase = true) && port == accountOrigin.port`) **and** `accountStore.isLocalOriginAllowed(parsed.scheme, parsed.host, parsed.port)` so one GReader account's feed items cannot probe a different LAN IP/port.
5. **Auth & Cache Key**:
   - `val isGReader = doc.providerId == ProviderType.GREADER.id`
   - `includeAccountAuthIfSameOrigin = isGReader` (`OkHttpAssetDownloader.fetchRawBytes` attaches `GoogleLogin auth=<token>` **only** when `targetUrl` matches `GReaderAuth.serverBaseUrl` scheme/host/port).
   - `cacheKey`:
     - If `isGReader`: `"greader:${doc.accountId}:$canonicalUrl"` (isolates accounts cleanly and allows `accountId`-scoped cooldown clearing & pruning).
     - Else (`Feedbin`, `Readwise`, etc.): `"url:$canonicalUrl"` (deduplicates shared CDN icon URLs across `Feed` and `Later`).
6. **GReader `401` Behavior**:
   - `OkHttpAssetDownloader` does not hold `AccountCredentialsUpdater` and therefore throws `BackendException.Unauthorized(401)` if a GReader `ClientLogin` token has expired on a same-origin `/i/...` icon URL.
   - `FaviconCacheRepository` catches `BackendException.Unauthorized`, **never** leaks auth headers to other hosts (`includeAccountAuthIfSameOrigin = false` on Tier 2), **never** sets `needsReauth = true` from passive UI thumbnail loads, **never** writes a `24h` `.fail` disk marker (instead recording a `60s` transient in-memory cooldown cleared immediately when `clearGReaderAuthCooldowns(AccountId(accountId))` runs on the next `FEED` sync), and falls through to Tier 2 (if the site host is public) or Tier 3 Monogram (for private homelab feeds).

### 2.3 Tier 2: Google `s2/favicons` Lookup (`https://www.google.com/s2/favicons?domain=<host>&sz=64`)

1. **Host Candidate Extraction Order**:
   `normalizePublicFallbackHost(doc.feedHomeUrl, doc.providerId) ?: normalizePublicFallbackHost(doc.sourceUrl, doc.providerId)`
   Because normalization + SSRF/privacy filtering happens per candidate rather than only on raw host presence, a malformed, private/LAN, `.local`, single-label, or Readwise-internal `doc.feedHomeUrl` still falls through cleanly to a valid public `doc.sourceUrl`.
2. **Strict Privacy, SSRF & Injection Guards (`normalizePublicFallbackHost(rawUrl, providerId)`)**:
   Extract `rawHost = PlainTextSanitizer.sanitizeHttpUrl(rawUrl)?.toHttpUrlOrNull()?.host` (returning `null` on malformed URLs), then reject (`return null`, skipping candidate) if **any** check fails:
   1. Trim whitespace, strip enclosing `[` / `]`, strip trailing `.`, lowercase (`Locale.US`). Reject if empty, contains whitespace, control chars, `:`, `/`, `?`, `#`, `@`, or `%`.
   2. Convert IDN safely: `runCatching { java.net.IDN.toASCII(rawHost, java.net.IDN.USE_STD3_ASCII_RULES) }.getOrNull()?.trimEnd('.')?.lowercase(Locale.US) ?: return null`.
   3. Reject if `isLocalOrPrivateHost(asciiHost)` is `true` (loopback, RFC 1918, link-local, CGNAT, ULA, `localhost`, `.local`, `.lan`, `home.arpa`).
   4. Reject single-label hostnames (`'.' !in asciiHost`).
   5. Reject local/reserved hostnames & TLDs (exact match or `.<suffix>`):
      `.local`, `.lan`, `.home`, `.internal`, `.localhost`, `.arpa`, `.test`, `.invalid`, `.localdomain`, `.onion`, `.example`.
   6. Reject Readwise internal hosts on Readwise documents (`providerId == ProviderType.READWISE.id`):
      reject when `asciiHost == "readwise.io" || asciiHost.endsWith(".readwise.io")` (covers `readwise.io`, `read.readwise.io`, `api.readwise.io`, etc.).
   7. Reject IPv4/IPv6 literals and enforce strict DNS syntax **before** URL interpolation:
      - Total length `in 1..253`
      - Every dot-separated label has length `in 1..63` and matches `^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$`
      - Final TLD label matches `^(?:[a-z]{2,63}|xn--[a-z0-9-]{1,59})$` (automatically rejects IPv4 dotted quads and numeric IP notations while supporting punycode TLDs).
3. **Google `s2/favicons` URL & Single Lookup**:
   - URL: `"${googleBaseUrl.trimEnd('/')}/s2/favicons?domain=$asciiHost&sz=64"` (`DEFAULT_GOOGLE_FAVICON_BASE_URL = "https://www.google.com"`, injectable in `FaviconCacheRepository` for `MockWebServer` tests).
   - **Single lookup per host**: never perform a second retry to the apex domain if the subdomain misses.
   - `includeAccountAuthIfSameOrigin = false`, `account = null`.
   - `cacheKey`: `"gfav:$asciiHost"`.
   - **Transport Guard Verification**: `https://www.google.com/...` passes `StrictTransportGuardInterceptor` cleanly (public HTTPS origin and public resolved peer IP). Conversely, `http://www.google.com/...` is blocked by `StrictTransportGuardInterceptor` in production.

### 2.4 Tier 3: Generated Monogram

1. **Source Text Selection**:
   - Generic placeholder names synthesized by `CatalogReconciler` / backends (`GENERIC_SOURCE_NAMES = setOf("article", "feed", "feedbin", "feedbin pages")`):
     - If `doc.sourceName.trim()` is non-blank and NOT in `GENERIC_SOURCE_NAMES`, try extracting from `doc.sourceName.trim()` first.
     - Else if a raw host (`(extractRawHost(doc.feedHomeUrl) ?: extractRawHost(doc.sourceUrl))?.removePrefix("www.")`) is available, extract from that human-readable host first (never from `"xn--..."` punycode unless the host itself was already punycode), falling back to `doc.sourceName.trim()` only if no host exists.
2. **Deterministic Character Extraction**:
   - Normalize via `java.text.Normalizer.normalize(candidate, Normalizer.Form.NFD)` and strip combining marks (`Character.getType(ch) == Character.NON_SPACING_MARK.toInt()`), so `"Échos"` → `'E'` and `"Über"` → `'U'`.
   - Scan code units in order for the first ASCII letter (`'a'..'z'`, `'A'..'Z'`) or digit (`'0'..'9'`), uppercase with `Locale.US`.
   - If none exists (e.g., non-Latin script without Latin host), set `FaviconMonogram(letter = null)` → `HomeFaviconBadge` draws a crisp 2-token `Canvas` feed/article fallback glyph (zero emoji, zero external font glyph).

### 2.5 `SafeKey` Mapping & Orphan Pruning Model

- Every `cacheKey` (`"greader:..."`, `"url:..."`, `"gfav:..."`) contains `:` and is automatically mapped by `SafeKey.toSafeFileStem(cacheKey)` (`core-eink/.../SafeKey.kt`) to a path-safe 67-char `"id_<sha256>"` filename stem with canonical parent containment verification.
- `FaviconKeyResolver.extractAllActiveSafeStems(docs)` computes `activeSafeStems: Set<String>` by mapping every `cacheKey` in `resolve(doc).orderedCacheKeys` through `SafeKey.toSafeFileStem(cacheKey)` across all remaining `DocumentKinds.ARTICLE` rows (`FEED` and `LATER`/`ARCHIVE`). Keeping both Tier 1 and Tier 2 stems of active articles ensures:
  - A working Tier 2 fallback (`gfav:...`) is retained if Tier 1 is `.fail`.
  - Tier 1 `.fail` markers for active articles are retained so broken URLs are not re-probed on every page load.
  - Disconnecting `FEED` never deletes `gfav:<host>` still referenced by an article in `LATER`.

---

## 3. Google `s2/favicons` Default-Globe Filter

Google `s2/favicons` returns HTTP `200` with a generic gray globe icon for domains without a real favicon (`?domain=<missing>&sz=64`).

### 3.1 Lazy Self-Healing Probe

- **Probe URL**: `"${googleFaviconBaseUrl.trimEnd('/')}/s2/favicons?domain=nxdomain.invalid&sz=64"`
  *(Note: `StrictTransportGuardInterceptor` validates `url.host` = `www.google.com`, so `nxdomain.invalid` in the query string is never flagged as a private/local host.)*
- **Fetch Budget**: `assetDownloader.fetchRawBytes(url = probeUrl, maxBytes = MAX_FAVICON_DOWNLOAD_BYTES /* 256 * 1024 */, account = null, includeAccountAuthIfSameOrigin = false)`.
- **Persistence in `AppPreferences` (`reader/app/.../AppPreferences.kt`)**:
  Add default-implemented methods on `AppPreferences` (preserving existing test fakes without boilerplate):
  ```kotlin
  fun getGoogleDefaultFaviconSha256(): String? = null
  fun getGoogleDefaultFaviconCheckedAtMs(): Long = 0L
  fun setGoogleDefaultFaviconCache(sha256: String?, checkedAtMs: Long) {}
  ```
  Implemented in `SharedPrefsAppPreferences` with keys:
  - `KEY_GOOGLE_DEFAULT_FAVICON_SHA256 = "google_default_favicon_sha256"`
  - `KEY_GOOGLE_DEFAULT_FAVICON_CHECKED_AT_MS = "google_default_favicon_checked_at_ms"`
  and implemented in-memory in `InMemoryAppPreferences` (`ReaderTestFakes.kt`).
- **TTL**: `GOOGLE_DEFAULT_GLOBE_TTL_MS = 30L * 24L * 60L * 60L * 1000L` (30 days).

### 3.2 Concurrency, Validation & Failure Semantics

1. **Single-Flight Probe**: Guarded by `googleProbeMutex = Mutex()` inside `FaviconCacheRepository`.
   - **Deadlock Rule**: Resolve `ensureGoogleDefaultGlobeSha256()` **before** acquiring `fetchSemaphore.withPermit` (never acquire `googleProbeMutex` while holding `fetchSemaphore`).
   - Double-check `(cachedSha256, checkedAtMs)` inside `googleProbeMutex.withLock`: if `!cachedSha256.isNullOrBlank() && checkedAtMs > 0L && (now - checkedAtMs) in 0L until GOOGLE_DEFAULT_GLOBE_TTL_MS`, return `cachedSha256` with zero network I/O.
2. **Payload Validation**: Before hashing, verify `probeBytes.isNotEmpty()`, `FaviconImageTranscoder.isLikelySupportedPayload(probeBytes)` is `true`, **and** `faviconTranscoder(probeBytes, colorMode) != null` (prevents hashing an HTML error/captive-portal page or truncated corrupt icon as the default globe!).
3. **Failure Handling & Backoff**:
   - Maintain `probeBackoffUntilMs: Long = 0L` inside `googleProbeMutex`:
     - If `!networkMonitor.isOnline` or `now < probeBackoffUntilMs`: return `cachedSha256` (stale hash if available, else `null`).
     - If the probe throws `IOException`, `BackendException.Network`, `BackendException.TransientServer`, or `BackendException.RateLimited`: set `probeBackoffUntilMs = now + TRANSIENT_PROBE_BACKOFF_MS` (`60_000L` = `60s`, or `retryAfterMs` bounded `5s..300s`).
     - If the probe throws `BackendException.PermanentProtocol` / `Deleted` (HTTP `4xx`) or returns empty/HTML/undecodable payload: set `probeBackoffUntilMs = now + INVALID_PROBE_BACKOFF_MS` (`24L * 3_600_000L` = `24h`) so a broken endpoint is not re-probed every `60s`.
   - **Never overwrite** an existing `google_default_favicon_sha256` / `google_default_favicon_checked_at_ms` on probe failure; return `cachedSha256` (falling back to `null` if none stored, which skips SHA-256 rejection).
   - Always rethrow `CancellationException`.
4. **Filtering on Google `s2/favicons` Fetch**:
   - Compute `rawSha256 = sha256Hex(rawBytes)` (`com.epod.reader.backends.common.sha256Hex`) **before** decoding/transcoding.
   - If `defaultGlobeSha256 != null && rawSha256 == defaultGlobeSha256`: treat as a Google miss, write `24h` `.fail` marker for `tier2.cacheKey` (`gfav:<host>`), and return `null` (falling through to Tier 3 Monogram).

---

## 4. Pure-Kotlin `IcoDecoder` & Lossless PNG Transcoder (`FaviconImageTranscoder`)

Many websites serve `.ico` containers containing either an embedded PNG or an uncompressed Windows BMP DIB (`BITMAPINFOHEADER`) — formats Android `BitmapFactory`/`ImageDecoder` do not consistently select or decode with ICO AND-mask alpha semantics.

### 4.1 Pure-Kotlin `IcoDecoder.kt`

Create `reader/app/src/main/kotlin/com/epod/reader/data/IcoDecoder.kt`:

```kotlin
sealed interface IcoDecodedFrame {
    data class EncodedPng(val pngBytes: ByteArray) : IcoDecodedFrame
    data class ArgbPixels(val width: Int, val height: Int, val argb: IntArray) : IcoDecodedFrame
}
```

1. **Container Validation (`ICONDIR` + `ICONDIRENTRY`)**:
   - Reject non-raster/XML/HTML payloads early (trimmed prefix starts with `<`: `<svg`, `<?xml`, `<html`, `<!DOCTYPE`) → return `null`.
   - Minimum length: `22` bytes (`6`-byte `ICONDIR` + at least one `16`-byte `ICONDIRENTRY`).
   - `ICONDIR`: `reserved = readUInt16LE(0)` must be `0`; `type = readUInt16LE(2)` must be `1` (ICO; reject `2` = CUR); `count = readUInt16LE(4)` must be `in 1..64`.
   - Verify `val dirEnd = 6 + count * 16` satisfies `dirEnd <= bytes.size`.
   - For each `ICONDIRENTRY` (`i in 0 until count` at `entryOff = 6 + i * 16`):
     - `width = (bytes[entryOff].toInt() and 0xFF).let { if (it == 0) 256 else it }`
     - `height = (bytes[entryOff + 1].toInt() and 0xFF).let { if (it == 0) 256 else it }`
     - `bitCount = readUInt16LE(bytes, entryOff + 6)`
     - `bytesInRes = readUInt32LE(bytes, entryOff + 8)` (`Long`)
     - `imageOffset = readUInt32LE(bytes, entryOff + 12)` (`Long`)
     - Validate bounds using `Long` math (zero `Int32` overflow):
       `imageOffset >= dirEnd.toLong()`, `bytesInRes > 0L`, `imageOffset + bytesInRes <= bytes.size.toLong()`, and `width in 1..MAX_FAVICON_SOURCE_PX && height in 1..MAX_FAVICON_SOURCE_PX`.
2. **Candidate Frame Scoring & Fallback**:
   - Score valid entries targeting `targetSizePx = 64`:
     1. Prefer `maxOf(width, height) >= 64` (smallest size first: `64 → 96 → 128 → 256`).
     2. Next `maxOf(width, height) in 32..63` (largest first: `48 → 40 → 32`).
     3. Next `< 32` (largest first: `24 → 16`).
     4. Tie-breakers: square (`width == height`) first, then highest effective bit depth (`32` for PNG magic or `0`-bpp PNG, else `32 > 24 > 8 > 4 > 1`).
   - Iterate scored candidates in order; if the top candidate fails to decode, try the next valid candidate before returning `null`.
3. **Embedded PNG Payload**:
   - Check magic `89 50 4E 47 0D 0A 1A 0A` (`bytesInRes >= 24`).
   - Slice `bytes.copyOfRange(offset, offset + size)`, validate PNG `IHDR` dimensions via `ImageHeaderSniffer.sniffBytes(pngSlice)` are `in 1..512 × 1..512`, and return `IcoDecodedFrame.EncodedPng(pngSlice)`.
4. **Windows BMP DIB (`BITMAPINFOHEADER` + Extended DIBs) Payload**:
   - Require `bytesInRes >= 40L`.
   - Support standard and extended DIB headers: `biSize in setOf(40, 52, 56, 108, 124)` and require `bytesInRes >= biSize.toLong()`.
   - `biWidth = readInt32LE(bytes, offset + 4)` must be `in 1..MAX_FAVICON_SOURCE_PX` (`512`).
   - `biHeightRaw = readInt32LE(bytes, offset + 8)`:
     - Must satisfy `biHeightRaw != 0 && biHeightRaw != Int.MIN_VALUE`.
     - `val topDown = biHeightRaw < 0`
     - `val absDibH = kotlin.math.abs(biHeightRaw.toLong())`
     - Resolve height unambiguously:
       ```kotlin
       val heightLong = when {
           absDibH == entryHeight.toLong() * 2L -> entryHeight.toLong()
           absDibH == entryHeight.toLong() -> entryHeight.toLong()
           (absDibH and 1L) == 0L -> absDibH / 2L
           else -> absDibH
       }
       ```
       Reject if `heightLong !in 1L..MAX_FAVICON_SOURCE_PX.toLong()`.
   - `biPlanes = readUInt16LE(bytes, offset + 12)` must be `1`.
   - `biBitCount = readUInt16LE(bytes, offset + 14)` must be in `{1, 4, 8, 24, 32}`.
   - `biCompression = readInt32LE(bytes, offset + 16)`:
     - Accept `0` (`BI_RGB`) for `{1, 4, 8, 24, 32}` bpp, **and** `3` (`BI_BITFIELDS`) for `32` bpp (extracting 3 channel bitmasks `rMask, gMask, bMask` from `offset + 40` plus optional `aMask` when `biSize in setOf(56, 108, 124)` at `offset + 52`, validating header+mask bounds `>= 52` bytes for `biSize == 40`).
     - Reject other unsupported DIB compressions inside `.ico` entries cleanly (allowing `decodeBestFrame` to try subsequent entries), while standalone Windows `"BM"` BMP downloads use the bounds-checked (`<= 512 × 512`) platform decode path in §4.2.
   - **Color Table & Bounds** (`biBitCount <= 8`):
     - `val maxPaletteEntries = 1 shl biBitCount` (`2`, `16`, or `256`).
     - `biClrUsed = readUInt32LE(bytes, offset + 32)` (`Long`).
     - Validate `biClrUsed <= maxPaletteEntries.toLong()`.
     - `colorCount = if (biClrUsed > 0L) biClrUsed.toInt() else maxPaletteEntries`. Require `colorCount in 1..256`.
     - `paletteOffset = offset + biSize`. Validate `paletteOffset.toLong() + colorCount.toLong() * 4L <= payloadEnd`. Read palette `B, G, R, reserved` as opaque `0xFF_RR_GG_BB`.
   - **XOR Pixel Data & 4-Byte Row Stride**:
     - `extraBitfieldsBytes = if (biCompression == 3 && biSize == 40) 12 else 0`
     - `xorOffset = offset + biSize + extraBitfieldsBytes + (if (biBitCount <= 8) colorCount * 4 else 0)`
     - `xorStride = ((width * biBitCount + 31) / 32) * 4`
     - Validate `xorOffset.toLong() + xorStride.toLong() * height.toLong() <= payloadEnd`.
     - Allocate `IntArray(width * height)` only **after** all dimension and byte-bound checks pass.
     - During `1/4/8` bpp pixel lookup, explicitly bounds-check `idx in 0 until colorCount` (reject frame cleanly to try next entry on out-of-range index—never throw `ArrayIndexOutOfBoundsException`).
     - Decode `32 bpp` (`BGRA` or `BI_BITFIELDS` masked `R/G/B/A`, tracking `hasNonZeroAlpha`), `24 bpp` (`BGR`, opaque), `8 bpp` (palette index), `4 bpp` (high nibble even `x`, low nibble odd `x`), `1 bpp` (MSB-first bit `7 - (x and 7)`).
   - **Row-Aligned 32-bit Alpha Quirk & 1-bit AND Mask**:
     - `andOffset = xorOffset.toLong() + xorStride.toLong() * height.toLong()`
     - `andStride = ((width + 31) / 32) * 4`
     - `hasAndMask = andOffset + andStride.toLong() * height.toLong() <= payloadEnd`
     - For DIB row `r in 0 until height`:
       - Destination pixel row is `y = if (topDown) r else (height - 1 - r)`.
       - XOR pixel row is read at `xorOffset + r.toLong() * xorStride`.
       - When applying the `1`-bit AND mask (`1/4/8/24 bpp`, or `32 bpp` with `!hasNonZeroAlpha`), read the AND mask at matching DIB row `andRow = andOffset + r.toLong() * andStride` (`bit = ((bytes[(andRow + (x ushr 3)).toInt()].toInt() and 0xFF) ushr (7 - (x and 7))) and 1`; `bit == 1` → transparent `alpha = 0`, `bit == 0` → opaque `0xFF`).
       - For `32 bpp` with `hasNonZeroAlpha == true`: keep embedded 8-bit alpha verbatim and ignore AND mask.
       - For `32 bpp` with `!hasNonZeroAlpha` and `!hasAndMask`: set all pixels opaque (`0xFF`).

### 4.2 Lossless PNG Transcoder (`FaviconImageTranscoder.kt`)

Create `reader/app/src/main/kotlin/com/epod/reader/data/FaviconImageTranscoder.kt`:

- **Constants**:
  - `MAX_FAVICON_DOWNLOAD_BYTES = 256 * 1024` (`256 KB`)
  - `MAX_FAVICON_SOURCE_PX = 512`
  - `FAVICON_TARGET_SIZE_PX = 64`
  - `EINK_FAVICON_SUFFIX = ".mono.png"`
  - `COLOR_FAVICON_SUFFIX = ".color_icon.png"`
- **Payload Pre-Check (`isLikelySupportedPayload(bytes: ByteArray): Boolean`)** *(pure Kotlin, zero `Bitmap` allocation)*:
  1. Reject empty, `bytes.size > MAX_FAVICON_DOWNLOAD_BYTES`, or XML/SVG/HTML text prefixes (`<`).
  2. Check `ImageHeaderSniffer.sniffBytes(bytes)` → if non-null (`PNG`, `JPEG`, `GIF`, `WebP`), return `w in 1..MAX_FAVICON_SOURCE_PX && h in 1..MAX_FAVICON_SOURCE_PX`.
  3. Else check Windows BMP `"BM"` magic (`bytes.size >= 26 && bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte()`) → inspect DIB header `biWidth` & `abs(biHeight)` at bytes `18..25` and return `w in 1..MAX_FAVICON_SOURCE_PX && h in 1..MAX_FAVICON_SOURCE_PX`.
  4. Else check `IcoDecoder.isIcoContainer(bytes)` → return `IcoDecoder.decodeBestFrame(bytes, FAVICON_TARGET_SIZE_PX) != null`.
- **Transcode Pipeline (`transcodeToFaviconPng(rawBytes: ByteArray, colorMode: Boolean): ByteArray?`)**:
  1. Reject empty bytes, `rawBytes.size > MAX_FAVICON_DOWNLOAD_BYTES`, or XML/SVG/HTML text prefixes (`<`).
  2. **Pure-JVM Fallback (`!isAndroidBitmapRuntimeAvailable`, matching `MonochromeLuminanceConverter.kt:137-141`)**:
     - When Android `Bitmap` runtime is unavailable (`isReturnDefaultValues = true` in JVM unit tests), validate `isLikelySupportedPayload(rawBytes)` and return an extracted PNG/supported byte payload if valid, else `null` (while `FaviconCacheRepositoryTest` injects explicit `faviconTranscoder` / `bitmapDecoder` / `darkPlateDetector` lambdas and `FaviconImageTranscoderTest` verifies pure-Kotlin `scaleArgbPixels`, `convertArgbToMonochrome`, `needsLightPlateOnDark(argbPixels)`, and `isLikelySupportedPayload` directly).
  3. On Android runtime (`isAndroidBitmapRuntimeAvailable == true`):
     - If `IcoDecoder.isIcoContainer(rawBytes)`, call `IcoDecoder.decodeBestFrame(rawBytes, FAVICON_TARGET_SIZE_PX)`:
       - `IcoDecodedFrame.EncodedPng` → pass extracted PNG slice to raster decode path below.
       - `IcoDecodedFrame.ArgbPixels` → apply aspect-preserving downscale (`scaleArgbPixels` when `width > 64 || height > 64`) and mode pixel transform in pure Kotlin, build `Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)`, then compress PNG.
     - Otherwise (`PNG`, `JPEG`, `GIF`, `WebP`, or bounds-checked `"BM"` BMP):
       - Pre-validate bounds **before** pixel allocation using `ImageHeaderSniffer.sniffBytes(rasterBytes)` (or BMP `18..25` dimensions) AND `BitmapFactory.Options().apply { inJustDecodeBounds = true }`. Reject if dimensions are `<= 0` or `> MAX_FAVICON_SOURCE_PX` (`512`).
       - Decode with `ImageDecoder` (`ALLOCATOR_SOFTWARE`, `isMutableRequired = true`, `setTargetSize` when `> 64`) with `BitmapFactory` fallback (`computePowerOfTwoSampleSize`, `ARGB_8888`, `inMutable = true`, plus aspect-preserving `createScaledBitmap(..., filter = true)` only if `width > 64 || height > 64`).
  4. **Mode-Specific Pixel Conversion & PNG Compression**:
     - **E-Ink (`colorMode == false` → `.mono.png`)**:
       - Convert every pixel via `MonochromeLuminanceConverter.argbToMonochromeArgb(argb)` (composites alpha over `#FFFFFF`, applies Rec. 601 luma + `sCurveLut`).
       - `bitmap.setHasAlpha(false)`
       - Compress strictly with `Bitmap.CompressFormat.PNG`, quality `100`.
     - **Non-E-Ink (`colorMode == true` → `.color_icon.png`)**:
       - Preserve RGB + original alpha channel (do **not** composite over white; do **not** call `setHasAlpha(false)`).
       - Compress strictly with `Bitmap.CompressFormat.PNG`, quality `100` (never JPEG).
- **Bitmap Decode & Dark-Plate Heuristic (`decodeCachedFavicon` & `FaviconBitmap`)**:
  - E-Ink (`!colorMode`): decode with `Bitmap.Config.RGB_565` (`MonochromeLuminanceConverter.decodeSampledRgb565(bytes, FAVICON_TARGET_SIZE_PX, FAVICON_TARGET_SIZE_PX)`), `needsLightPlateOnDark = false`.
  - Non-E-Ink (`colorMode`): decode with `Bitmap.Config.ARGB_8888` (`BitmapFactory` with `inPreferredConfig = ARGB_8888` + `inSampleSize` if `> 64`), and compute `FaviconBitmap(bitmap, needsLightPlateOnDark)` off the Main thread via `needsLightPlateOnDark(bitmap)` (returns `true` only when `>= 10%` of pixels are transparent `alpha < 128`, opaque pixel mean Rec. 601 luma `< 72`, and `< 5%` of visible pixels are bright `luma >= 150` or vivid `maxRgb >= 110 && (maxRgb - minRgb) >= 60`).

---

## 5. `FaviconCacheRepository` Concurrency, Negative Caching, Eviction & Lifecycle

Create `reader/app/src/main/kotlin/com/epod/reader/data/FaviconCacheRepository.kt`:

```kotlin
class FaviconCacheRepository(
    private val faviconsDir: File,
    private val assetDownloader: AssetDownloader,
    private val accountStore: AccountStore,
    private val appPreferences: AppPreferences,
    private val networkMonitor: NetworkMonitor,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val colorModeProvider: () -> Boolean = { false },
    private val googleFaviconBaseUrl: String = FaviconKeyResolver.DEFAULT_GOOGLE_FAVICON_BASE_URL,
    private val faviconTranscoder: (ByteArray, Boolean) -> ByteArray? = FaviconImageTranscoder::transcodeToFaviconPng,
    private val bitmapDecoder: (ByteArray, Boolean) -> Bitmap? = FaviconImageTranscoder.DEFAULT_BITMAP_DECODER,
    private val darkPlateDetector: (Bitmap) -> Boolean = FaviconImageTranscoder::needsLightPlateOnDark,
    private val maxDiskFiles: Int = MAX_FAVICON_DISK_FILES,
)
```

### 5.1 Memory & Disk Storage

- **Disk Directory**: `File(appContext.filesDir, "favicons")` — isolated from `covers/`.
- **RAM Cache**: `BoundedMemoryCache<String, FaviconBitmap>(maxBytes = MAX_FAVICON_MEMORY_BYTES /* 1024 * 1024 */)` keyed by `"${if (colorMode) "color" else "mono"}:${SafeKey.toSafeFileStem(cacheKey)}"` so `memKey.substringAfter(':')` matches disk filename stems 1:1.
- **Change Notification**: Expose `private val _cacheVersionFlow = MutableStateFlow(0)` / `val cacheVersionFlow: StateFlow<Int> = _cacheVersionFlow.asStateFlow()`, incremented when new non-null favicons finish caching (`prefetchForDocs` emits once at the end of a non-empty batch) or when `clearCache()` / `pruneOrphanedFavicons()` removes entries.
- **Disk Files** via `SafeKey.resolveChildFile(faviconsDir, cacheKey, suffix)`:
  - `".mono.png"` (E-Ink monochrome)
  - `".color_icon.png"` (Non-E-Ink lossless color PNG)
  - `".fail"` (`24h` TTL negative cache marker storing timestamp UTF-8 text)
- **Throttled Disk LRU Touch**: On disk cache hit, update `file.setLastModified(now)` only if `now - file.lastModified() > LRU_TOUCH_THROTTLE_MS` (`6L * 3_600_000L`) to avoid flash wear on repeated page turns.

### 5.2 Cancellation-Isolated Single-Flight Coalescing & Lock Ordering

1. **In-Flight Map**:
   - `private data class InFlightKey(val cacheKey: String, val colorMode: Boolean, val generation: Long)`
   - `private val inFlightLock = Any()`
   - `private val inFlight = HashMap<InFlightKey, Deferred<SourceOutcome>>()`
2. **Leak-Free Caller Isolation (No `LAZY` Orphan Bug)**:
   - Inside `synchronized(inFlightLock)`:
     ```kotlin
     val existing = inFlight[inFlightKey]?.takeIf { it.isActive }
     val deferred = if (existing != null) {
         existing
     } else {
         lateinit var self: Deferred<SourceOutcome>
         self = scope.async(ioDispatcher, start = CoroutineStart.LAZY) {
             try {
                 resolveSingleSourceInternal(source, resolvedAccount, colorMode, expectedGen)
             } finally {
                 synchronized(inFlightLock) {
                     if (inFlight[inFlightKey] === self) {
                         inFlight.remove(inFlightKey)
                     }
                 }
             }
         }
         inFlight[inFlightKey] = self
         self.start()
         self
     }
     ```
   - Call `self.start()` **before** leaving `synchronized(inFlightLock)` so even if the initiating caller cancels immediately before `deferred.await()`, the `SupervisorJob`-backed `scope` coroutine still runs its `finally` block and removes `(inFlightKey, self)` from `inFlight` (never leaking map entries or calling `remove` on a newer replacement).
   - Callers await `deferred.await()` outside `inFlightLock`: cancelling one page row's `LaunchedEffect` only cancels that `await()`, leaving shared work intact for other rows or prefetches.
   - **Test Contract**: Unit tests using `runTest` must pass `scope = backgroundScope` so `runTest` finishes cleanly without stalling `advanceUntilIdle()`.
3. **Bounded Network Concurrency & Lock Ordering**:
   - `fetchSemaphore = Semaphore(MAX_CONCURRENT_FAVICON_FETCHES /* 4 */)` — acquired **only** when performing network I/O (never for RAM/disk hits).
   - `googleProbeMutex = Mutex()` — resolved **before** acquiring `fetchSemaphore` (never acquire `googleProbeMutex` inside `fetchSemaphore`, preventing deadlocks).
   - `diskWriteMutex = Mutex()` — protects atomic PNG/fail writes, `enforceDiskLimitLocked()`, `pruneOrphanedFavicons()`, `clearFailureMarkers()`, and `clearCache()`; **never** held across network I/O.
   - `cacheGeneration = AtomicLong(0L)`:
     - `clearCache()` increments `cacheGeneration` **before** locks, clears `memoryBitmapCache`, `knownFailedTier1Keys`, and `transientCooldownUntilMs`, cancels & clears stale entries from `inFlight` inside `synchronized(inFlightLock)`, then under `diskWriteMutex.withLock` deletes all files in `faviconsDir`, clears `lastWriteEpochByFileName`, resets `estimatedDiskFileCount = 0`, and increments `_cacheVersionFlow`.
     - Every disk write and RAM `put` checks `cacheGeneration.get() == expectedGen` inside `diskWriteMutex.withLock` / before `memoryBitmapCache.put(...)` so an in-flight fetch can never resurrect wiped files or RAM entries.

### 5.3 Resolution Execution, Negative Caching & Offline Reconnect

1. **Public Read & Load APIs**:
   - `fun peekCachedBitmap(doc: ReaderDocumentEntity): FaviconBitmap?`:
     - Returns `null` immediately if `doc.kind != DocumentKinds.ARTICLE`.
     - Snapshot `val colorMode = isColorMode` once at entry and resolve `spec = FaviconKeyResolver.resolve(doc)`.
     - Check RAM for `spec.tier1` first (`memoryKey(SafeKey.toSafeFileStem(tier1.cacheKey), colorMode)`).
     - Fall back to peeking RAM for `spec.tier2` when `spec.tier1 == null`, `spec.tier1.cacheKey in knownFailedTier1Keys`, **or** `isInTransientCooldown(spec.tier1.cacheKey, nowMs())` (so page revisits during a `60s` Tier 1 transient cooldown show cached `tier2` immediately instead of flashing a monogram!). Never runs disk/network I/O on Main thread.
   - `suspend fun getOrLoadFavicon(doc: ReaderDocumentEntity): FaviconBitmap?`:
     - Returns `null` if `doc.kind != DocumentKinds.ARTICLE`.
     - Snapshots `val colorMode = isColorMode` once, resolves `spec`, and delegates to `resolveSpec(spec, colorMode)`.
   - `suspend fun loadFaviconsForPage(docs: List<ReaderDocumentEntity>): Map<String, FaviconBitmap?>`:
     - Snapshots `val colorMode = isColorMode` once, filters to `doc.isArticle`, resolves `spec` per doc, peeks RAM synchronously for hits, deduplicates remaining docs by `spec.stableBatchKey`, resolves unique missing specs concurrently via `coroutineScope { uniqueSpecs.map { spec -> async { spec.stableBatchKey to resolveSpec(spec, colorMode) } }.awaitAll().toMap() }`, and maps results back to `doc.id`.
   - `suspend fun prefetchForDocs(docs: List<ReaderDocumentEntity>, maxCount: Int = MAX_SYNC_FAVICON_PREFETCH /* 40 */, shouldContinue: () -> Boolean = { true })`:
     - Called asynchronously from `SyncCoordinator` on `prefetchScope` after `FEED` / `LATER` sync completes.
     - Skips if `!networkMonitor.isOnline` or `!shouldContinue()`.
     - Snapshots `val colorMode = isColorMode` and deduplicates `docs` by **`spec.stableBatchKey`** (NOT `orderedCacheKeys.firstOrNull()`, so distinct sites whose broken `tier1` icon URL collides still prefetch their unique `tier2` Google host).
     - Active-target skip check before counting toward `maxCount = 40`:
       - If `spec.tier1 != null` has an active-mode `.png` on disk (`hasActiveDiskFile`) → skip spec (already cached).
       - Else if `spec.tier1 != null` and `!hasFreshFailMarker(spec.tier1.cacheKey)` and `!isInTransientCooldown(spec.tier1.cacheKey)` → needs fetch (keep).
       - Else (no usable `tier1`): check `spec.tier2` — if `spec.tier2 != null` and neither has active-mode `.png` on disk nor fresh `.fail` / active cooldown → needs fetch (keep); else skip.
     - Resolves up to `maxCount = 40` unique pending specs concurrently (bounded internally by `fetchSemaphore(4)`), re-checking `shouldContinue()` and `networkMonitor.isOnline` before each spec, and bumps `_cacheVersionFlow` **once** after the loop if at least one non-null bitmap was newly cached.
2. **Tier 1 → Tier 2 Execution Inside `resolveSpec(spec, colorMode)`**:
   - Step 1 (`spec.tier1`):
     - Before network fetch: look up `val account = tier1.accountId?.let { accountStore.accountFor(AccountId(it)) }`. If `tier1.includeAccountAuthIfSameOrigin && (account == null || account.provider != ProviderType.GREADER)`, treat as unavailable and proceed to Step 2.
     - If `tier1.isLocalOrPrivateOrigin`: parse `tier1.url` and `(account?.credentials as? AuthCredentials.GReaderAuth)?.serverBaseUrl?.toHttpUrlOrNull()`, and require **both** exact same-origin match (`scheme`, case-insensitive `host`, `port`) **and** `accountStore.isLocalOriginAllowed(parsed.scheme, parsed.host, parsed.port)` before touching the network.
     - Try `resolveSingleSource(tier1, account, colorMode)`:
       - Hit → return bitmap.
       - Miss → if `.fail` was written/observed, add `tier1.cacheKey` to `knownFailedTier1Keys`, and proceed to Step 2.
   - Step 2 (`spec.tier2`): Try `resolveSingleSource(tier2, account = null, colorMode)` → return bitmap or `null`.
   - `suspend fun clearGReaderAuthCooldowns(accountId: AccountId)`: removes entries from `transientCooldownUntilMs` whose key starts with `"greader:${accountId.value}:"`.
3. **Permanent `.fail` vs Transient Cooldown**:
   - **Reconnect Edge Detection (0 Hz)**: Maintain `lastConnected = AtomicBoolean(networkMonitor.isOnline)`. On each entry to `resolveSpec` / `isInTransientCooldown()`, if `!networkMonitor.isOnline`, set `lastConnected.set(false)`; if `networkMonitor.isOnline && lastConnected.compareAndSet(false, true)`, call `transientCooldownUntilMs.clear()`. Zero background `collect` loops.
   - **Permanent failures → write `24h` `.fail` (`FAILURE_MARKER_TTL_MS = 24L * 3_600_000L`)**:
     - `BackendException.PermanentProtocol` (`status in 400..499` excluding `401`/`429` — ensure `FakeAssetDownloader.statusException` in `ReaderBackendTestFakes.kt` matches `OkHttpAssetDownloader.mapAssetHttpError` for all `4xx`, including `410`!), `BackendException.Deleted`.
     - Google default-globe SHA-256 match.
     - Empty payload, SVG/HTML/non-raster, dimensions `> 512 × 512`, or undecodable bytes (`transcoder == null`).
   - **Transient failures → `60_000 ms` in-memory `transientCooldownUntilMs` (never write `.fail`)**:
     - Offline (`!networkMonitor.isOnline`).
     - `IOException` / `BackendException.Network`.
     - `BackendException.RateLimited` (`429`, honor `(err.retryAfterMs ?: 60_000L).coerceIn(5_000L, 300_000L)`).
     - `BackendException.TransientServer` (`5xx`).
     - `BackendException.Unauthorized` (`401` on GReader Tier 1; also cleared immediately via `clearGReaderAuthCooldowns(account.id)` on Feed sync success).
   - **Offline Sibling Fallback**:
     - When `!colorMode` vs `colorMode` file is missing on disk and network fetch cannot proceed (offline or transient failure), check the sibling file (`cachedFileFor(cacheKey, !colorMode)`). If present, decode and return it **without** writing the active mode's disk file or polluting the active mode's RAM cache.

### 5.4 Disk File Cap (`MAX_FAVICON_DISK_FILES = 1_000`) & Lifecycle Wiring

1. **Deterministic Disk LRU Eviction & Write-Epoch Bookkeeping**:
   - Constants: `MAX_FAVICON_DISK_FILES = 1_000`.
   - Maintain `private var estimatedDiskFileCount = -1`, `private val writeEpoch = AtomicLong(0L)`, and `private val lastWriteEpochByFileName = mutableMapOf<String, Long>()` inside `diskWriteMutex`:
     - Lazily initialize `if (estimatedDiskFileCount < 0)` on first disk write by counting regular non-`.tmp` files in `faviconsDir`.
     - Every committed `.mono.png`, `.color_icon.png`, or `.fail` write increments `writeEpoch` (`val epoch = writeEpoch.incrementAndGet()`), records `lastWriteEpochByFileName[destFile.name] = epoch`, and increments `estimatedDiskFileCount` if the destination file did not already exist.
     - Whenever `estimatedDiskFileCount > MAX_FAVICON_DISK_FILES`, run `enforceDiskLimitLocked()` immediately inside `diskWriteMutex`:
       1. Delete expired `.fail` files (`now - lastModified >= FAILURE_MARKER_TTL_MS`), dropping their names from `lastWriteEpochByFileName`.
       2. If still `> MAX_FAVICON_DISK_FILES`, sort remaining regular non-`.tmp` files by `lastModified()` ascending (tie-break by `name`) and delete oldest until `<= MAX_FAVICON_DISK_FILES`, dropping deleted filenames from `lastWriteEpochByFileName`.
       3. Reset `estimatedDiskFileCount` to remaining count (and evict deleted stems from `memoryBitmapCache` if no file remains for that stem).
   - **`pruneOrphanedFavicons(activeSafeStems: Set<String>, preserveEpochAfter: Long = Long.MAX_VALUE)`** inside `diskWriteMutex.withLock`:
     - List regular non-`.tmp` files in `faviconsDir`. For each file, extract `stem` (strip `.mono.png` / `.color_icon.png` / `.fail`).
     - Keep `file` iff `stem in activeSafeStems || (lastWriteEpochByFileName[file.name] ?: 0L) > preserveEpochAfter`; otherwise delete `file` and `lastWriteEpochByFileName.remove(file.name)`. Record `survivingStems = activeSafeStems + stemsOfEpochKeptFiles`.
     - Sync in-memory caches atomically with disk:
       - `memoryBitmapCache.retainIf { memKey -> memKey.substringAfter(':') in survivingStems }`
       - `knownFailedTier1Keys.removeIf { SafeKey.toSafeFileStem(it) !in survivingStems }`
       - `val now = nowMs(); transientCooldownUntilMs.entries.removeIf { (k, exp) -> exp <= now || SafeKey.toSafeFileStem(k) !in activeSafeStems }`
   - **`clearFailureMarkers()`** inside `diskWriteMutex.withLock`:
     - Delete all `*.fail` files in `faviconsDir`, remove their filenames from `lastWriteEpochByFileName`, recompute `estimatedDiskFileCount` if initialized, and clear `knownFailedTier1Keys.clear()` + `transientCooldownUntilMs.clear()`.
2. **Exact Lifecycle Call Sites**:
   - **`AppContainer.kt`**:
     - Add `val faviconCacheRepository: FaviconCacheRepository by lazy { ... }` (`File(appContext.filesDir, "favicons")`, `assetDownloader`, `accountStore`, `appPreferences`, `networkMonitor`, `scope = appScope`, `ioDispatcher = Dispatchers.IO`, `colorModeProvider = { appPreferences.nonEInkModeFlow.value }`).
     - Add `File(appContext.filesDir, "favicons").mkdirs()` alongside `covers/` in `prewarmAsync()`.
     - Pass `faviconCacheRepository = faviconCacheRepository` to `ContentDownloadManager`, `SyncCoordinator` (plus `prefetchScope = appScope`), and `ReaderViewModel.Factory`.
   - **`ContentDownloadManager.kt`**:
     - Add optional constructor param `private val faviconCacheRepository: FaviconCacheRepository? = null`.
     - Append `val faviconBytes: Long = 0L` as the **6th** defaulted field on `StorageStats` (`totalBytes = articleBytes + bookBytes + coverBytes + faviconBytes`), populated in `computeStorageStats()` via `faviconCacheRepository?.totalDiskBytes() ?: 0L` (existing positional `StorageStats(0, 0, 0L, 0L, 0L)` in `ReaderUiModels.kt:178` and named calls in `EInkFormattersTest.kt:118` remain compatible).
     - In `EInkFormatters.formatStorageSummary(stats)`: keep exact string `"%.1f MB total (%d articles %.1f MB · %d books %.1f MB · covers %.1f MB)"` when `stats.faviconBytes <= 0L`, and insert `" · icons %.1f MB"` **inside** the closing parenthesis when `stats.faviconBytes > 0L`:
       `"%.1f MB total (%d articles %.1f MB · %d books %.1f MB · covers %.1f MB · icons %.1f MB)"`.
     - In `clearAllLocalFiles()`: synchronously call `faviconCacheRepository?.clearCache()` alongside `artworkRepository.clearAllCovers()`.
   - **`SyncCoordinator.kt` / `SyncMutationDelegate.kt`**:
     - **Race-Free Write-Epoch Contract**: Any caller computing `activeSafeStems` via `FaviconKeyResolver.extractAllActiveSafeStems(...)` MUST read `val snapshotEpoch = faviconCacheRepository?.currentWriteEpoch() ?: 0L` immediately **before** `val remainingDocs = outboxDbMutex.withLock { documentDao.getAll() }`, release `outboxDbMutex`, and pass `preserveEpochAfter = snapshotEpoch` into `pruneOrphanedFavicons(...)`.
     - Add optional constructor params `private val faviconCacheRepository: FaviconCacheRepository? = null` and `private val prefetchScope: CoroutineScope? = null` at the end of `SyncCoordinator` (forwarding `faviconCacheRepository` and `activeFaviconPrefetchJobs = ConcurrentHashMap<TabSlot, Job>()` to `SyncMutationDelegate`).
     - **`dispatchOrphanFileCleanup` (`SyncCoordinator.kt:364-396`)**:
       - Extend signature to `dispatchOrphanFileCleanup(idsToPrune: Collection<String>, pruneBookCovers: Boolean, pruneFavicons: Boolean = false)` and update guard to `if (idsToPrune.isEmpty() && !pruneBookCovers && !pruneFavicons) return`.
       - Inside `cleanup`: **never** call `clearCache()` inside an async cleanup block (even when `activeSafeStems` is empty, as doing so bypasses `preserveEpochAfter` and races with concurrent fetches!). Instead:
         ```kotlin
         if (pruneFavicons && faviconCacheRepository != null) {
             val snapshotEpoch = faviconCacheRepository.currentWriteEpoch()
             val remainingDocs = outboxDbMutex.withLock { documentDao.getAll() }
             val activeSafeStems = FaviconKeyResolver.extractAllActiveSafeStems(remainingDocs)
             faviconCacheRepository.pruneOrphanedFavicons(
                 activeSafeStems = activeSafeStems,
                 preserveEpochAfter = snapshotEpoch,
             )
         }
         ```
     - **`ensureIntegrity()` (`SyncCoordinator.kt:239-362`)**:
       - When `hasPendingLegacyResidualWipe()` clears all legacy state (inside `integrityMutex.withLock` before `_isCoreReadyFlow.value = true`): synchronously call `faviconCacheRepository?.clearCache()`, then pass `pruneFavicons = false` to `dispatchOrphanFileCleanup`.
       - When invalid account/tab rows are cleaned up: compute `pruneFavicons = (TabSlot.FEED.name in invalidDocTabs || TabSlot.LATER.name in invalidDocTabs || hasInvalidDocAccount) && idsToPrune.isNotEmpty()` and pass `pruneFavicons = pruneFavicons` to `dispatchOrphanFileCleanup(...)`.
     - **`syncTabInternal()` (`SyncCoordinator.kt`)**:
       - On `TabSlot.FEED` sync success (after outbox/reconcile): if `account.provider == ProviderType.GREADER`, call `faviconCacheRepository?.clearGReaderAuthCooldowns(account.id)`.
       - Inside `tabSyncMutexes.getValue(tab).withLock { ... }` synchronously right after `if (tab == TabSlot.BOOKS && reconcileOutcome.removedIds.isNotEmpty()) { artworkRepository.pruneOrphanedCovers(...) }` (NOT via `dispatchOrphanFileCleanup`):
         if `(tab == TabSlot.FEED || tab == TabSlot.LATER) && reconcileOutcome.removedIds.isNotEmpty() && faviconCacheRepository != null`, capture `snapshotEpoch = faviconCacheRepository.currentWriteEpoch()` before `outboxDbMutex.withLock { documentDao.getAll() }` and call `faviconCacheRepository.pruneOrphanedFavicons(activeSafeStems, preserveEpochAfter = snapshotEpoch)`.
       - **Exact Sync Prefetch Candidate Query**: Before leaving `tabSyncMutexes.getValue(tab).withLock` on `FEED` / `LATER` sync success, query `outboxDbMutex.withLock { documentDao.getByTab(tab.name) }`:
         - `TabSlot.FEED`: filter `it.isArticle && it.location == DocumentLocations.FEED`, sort unread (`!it.isSeen`) first by `feedPublishedAtMs ASC, id ASC`, followed by seen (`it.isSeen`) by `feedPublishedAtMs DESC, id ASC` (matching `ReaderDatabase.observeFeedArticles()` + `HomePaginationHelper.partitionFeedArticles()`).
         - `TabSlot.LATER`: filter `it.isArticle && (it.location == DocumentLocations.LATER || it.location == DocumentLocations.ARCHIVE)`, sort `location == DocumentLocations.LATER` first, then `sortTimestampMs DESC, id ASC` (matching `ReaderDatabase.observeArticles()`).
       - **Non-Blocking Sync-Time Bounded Prefetch (Outside Mutexes)**:
         After `tabSyncMutexes.getValue(tab).withLock { ... }` returns `true` for `TabSlot.FEED` or `TabSlot.LATER` (never inside `tabSyncMutexes` / `outboxDbMutex` and never blocking `syncAll()`, `evictStaleOrExcessUnpinnedCache()`, `FeedSyncJobService`, or `refreshStorageStats()`!):
         If `faviconCacheRepository != null && prefetchedOrderCandidates.isNotEmpty() && networkMonitor.isOnline && isTabValid(tab, startEpoch, initialAccountId)`:
         - Cancel any prior `activeFaviconPrefetchJobs.remove(tab)?.cancel()`.
         - Launch on `prefetchScope` (wired to `appScope` in `AppContainer.kt`, running inline only if `prefetchScope == null` in unit tests):
           `faviconCacheRepository.prefetchForDocs(docs = prefetchedOrderCandidates, maxCount = MAX_SYNC_FAVICON_PREFETCH) { isTabValid(tab, startEpoch, initialAccountId) && networkMonitor.isOnline }`, removing `(tab, job)` in `finally`. Never gate on `wifiOnlyDownloads`.
     - **`clearUnpinnedCache()` (`SyncMutationDelegate.kt:776-779`)**:
       - Capture `val snapshotEpoch = faviconCacheRepository?.currentWriteEpoch() ?: 0L` before `outboxDbMutex.withLock { documentDao.getByTab(TabSlot.LATER.name) }`, compute `pinnedArticleSafeStems = FaviconKeyResolver.extractAllActiveSafeStems(laterDocs.filter { it.location == DocumentLocations.LATER && it.kind == DocumentKinds.ARTICLE })`, call `faviconCacheRepository?.clearFailureMarkers()`, and call `faviconCacheRepository?.pruneOrphanedFavicons(pinnedArticleSafeStems, preserveEpochAfter = snapshotEpoch)`.
     - **`disconnectTabInternal()` (`SyncMutationDelegate.kt:800-858`)**:
       - Cancel `activeFaviconPrefetchJobs.remove(tab)?.cancel()` alongside `activeTabJobs.remove(tab)?.cancel()`.
       - Inside `tabSyncMutexes.getValue(tab).withLock { tabFlushMutexes.getValue(tab).withLock { ... } }` when `tab == TabSlot.FEED || tab == TabSlot.LATER`, capture `snapshotEpoch` before `outboxDbMutex.withLock { documentDao.getAll() }` and call `faviconCacheRepository?.pruneOrphanedFavicons(FaviconKeyResolver.extractAllActiveSafeStems(remainingDocs), preserveEpochAfter = snapshotEpoch)`.
     - **`purgeRemoteDeletedDocument()` (`SyncMutationDelegate.kt:860-879`)**:
       - Respect existing `val purged = outboxDbMutex.withLock { ... }` and early-return `if (!purged || !isTabBoundToAccount(tab, callerEpoch, accountId)) return` (note: operates on single `docId: String`, not `removedIds`).
       - After local file cleanup when `(tab == TabSlot.FEED || tab == TabSlot.LATER)`: capture `val snapshotEpoch = faviconCacheRepository?.currentWriteEpoch() ?: 0L` before `val remainingDocs = outboxDbMutex.withLock { documentDao.getAll() }`, compute `activeSafeStems`, and call `faviconCacheRepository?.pruneOrphanedFavicons(activeSafeStems, preserveEpochAfter = snapshotEpoch)`.

---

## 6. E-Ink Anti-Flicker Page-Batch UI & Theme Rendering

### 6.1 `ReaderViewModel`, `ReaderUiState` & `HomeScreen` / `MainActivity` Plumbing

- **`ReaderUiModels.kt`**:
  - Append `val faviconCacheVersion: Int = 0` to `ReaderUiState`.
- **`ReaderViewModel.kt`**:
  - Add optional constructor param `private val faviconCacheRepository: FaviconCacheRepository? = null`.
  - When `faviconCacheRepository != null`, collect `faviconCacheRepository.cacheVersionFlow` on `viewModelScope` and update `_uiState.update { it.copy(faviconCacheVersion = version) }`.
  - Expose:
    ```kotlin
    fun peekCachedFavicon(doc: ReaderDocumentEntity): FaviconBitmap? =
        faviconCacheRepository?.peekCachedBitmap(doc)

    suspend fun loadFaviconBitmap(doc: ReaderDocumentEntity): FaviconBitmap? =
        faviconCacheRepository?.getOrLoadFavicon(doc)

    suspend fun loadFaviconsForPage(docs: List<ReaderDocumentEntity>): Map<String, FaviconBitmap?> =
        faviconCacheRepository?.loadFaviconsForPage(docs) ?: emptyMap()
    ```
  - Pass `container.faviconCacheRepository` in `ReaderViewModel.Factory`.
- **`MainActivity.kt`**:
  - Pass `faviconCacheVersion = state.faviconCacheVersion`, `peekCachedFavicon = viewModel::peekCachedFavicon`, `loadFaviconsForPage = viewModel::loadFaviconsForPage`, and `loadFaviconBitmap = viewModel::loadFaviconBitmap` into `HomeScreen(...)`.
- **`HomeScreen.kt`** *(and `HomeBannersAndBars.kt` compatibility)*:
  - Add defaulted parameters (so existing `@Preview` calls in `HomeBannersAndBars.kt:715, 766` remain 100% source-compatible with zero edits):
    - `faviconCacheVersion: Int = 0`
    - `peekCachedFavicon: (ReaderDocumentEntity) -> FaviconBitmap? = { null }`
    - `loadFaviconsForPage: suspend (List<ReaderDocumentEntity>) -> Map<String, FaviconBitmap?> = { emptyMap() }`
    - `loadFaviconBitmap: suspend (ReaderDocumentEntity) -> FaviconBitmap? = { null }`
  - In `nonEInkMode = false` (`FEED` and `LATER` `ArticleRowPage` calls): pass `isScreenInteractive`, `nonEInkMode`, `faviconCacheVersion`, `peekCachedFavicon`, and `loadFaviconsForPage`.
  - In `nonEInkMode = true` (`FEED` and `LATER` `EInkScrollableList` calls): delegate row rendering to `ScrollableArticleRow` (`HomeArticleRows.kt`) using `remember` + `LaunchedEffect` (NOT `produceState(..., key3 = isScreenInteractive)`, which resets state back to `initialValue` / flashes a monogram on screen wake!):
    ```kotlin
    @Composable
    internal fun ScrollableArticleRow(
        doc: ReaderDocumentEntity,
        meta: ArticleCardMeta,
        isSeenDisplay: Boolean,
        horizontalPadding: Dp,
        nonEInkMode: Boolean,
        isScreenInteractive: Boolean,
        faviconCacheVersion: Int,
        peekCachedFavicon: (ReaderDocumentEntity) -> FaviconBitmap?,
        loadFaviconBitmap: suspend (ReaderDocumentEntity) -> FaviconBitmap?,
        onOpenDocument: () -> Unit,
        modifier: Modifier = Modifier,
    ) {
        val spec = remember(doc.id, doc.sourceIconUrl, doc.feedHomeUrl, doc.sourceUrl, doc.sourceName, doc.kind) {
            FaviconKeyResolver.resolve(doc)
        }
        var favicon by remember(spec.stableBatchKey, nonEInkMode) {
            mutableStateOf(peekCachedFavicon(doc))
        }
        val lifecycleOwner = LocalLifecycleOwner.current
        LaunchedEffect(spec.stableBatchKey, nonEInkMode, isScreenInteractive, lifecycleOwner) {
            if (!isScreenInteractive || favicon != null) return@LaunchedEffect
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                if (favicon != null) return@repeatOnLifecycle
                val loaded = peekCachedFavicon(doc) ?: loadFaviconBitmap(doc)
                if (loaded != null) {
                    favicon = loaded
                }
            }
        }
        LaunchedEffect(spec.stableBatchKey, nonEInkMode, faviconCacheVersion) {
            if (favicon == null) {
                peekCachedFavicon(doc)?.let { favicon = it }
            }
        }
        ArticleRow(/* ... favicon = favicon, faviconMonogram = spec.monogram, nonEInkMode = nonEInkMode ... */)
    }
    ```

### 6.2 `ArticleRowPage` Single-Refresh Batching (`HomeArticleRows.kt`)

Inside `ArticleRowPage(...)`:
1. Compute `val faviconSpecs = remember(items) { items.associate { it.id to FaviconKeyResolver.resolve(it) } }`.
2. Compute `val pageRequestKey = remember(items, faviconSpecs) { items.map { it.id to faviconSpecs.getValue(it.id).stableBatchKey } }`.
3. Hold `var faviconsByDocId by remember(pageRequestKey, nonEInkMode) { mutableStateOf(items.associate { it.id to peekCachedFavicon(it) }) }`.
4. Maintain `val currentFavicons by rememberUpdatedState(faviconsByDocId)` and `val lifecycleOwner = LocalLifecycleOwner.current`.
5. Run a single `LaunchedEffect(pageRequestKey, nonEInkMode, isScreenInteractive, faviconCacheVersion, lifecycleOwner)`:
   - `if (!isScreenInteractive) return@LaunchedEffect`
   - `lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED)`:
     - `val missingDocs = snapshotItems.filter { it.isArticle && existing[it.id] == null }`
     - `if (missingDocs.isEmpty()) return@repeatOnLifecycle`
     - Synchronously resolve `peekCachedFavicon(doc)` hits first, then call `loadFaviconsForPage(stillMissing)` for remaining misses.
     - Commit **once** only if `mergedNew.any { (id, _) -> latest[id] == null }`:
       `faviconsByDocId = latest + mergedNew`
     - *(If screen is off or backgrounded, `LaunchedEffect` / `repeatOnLifecycle` stays `0 Hz`; once interactive & resumed or after background prefetch increments `faviconCacheVersion`, newly cached icons upgrade monograms in a single page batch; if all missing docs return `null`, **0** extra recompositions occur.)*
6. Wire `favicon = faviconsByDocId[doc.id]` and `faviconMonogram = faviconSpecs[doc.id]?.monogram` into **both** `ArticleRow(...)` call sites inside `ArticleRowPage`:
   - `HomeArticleRows.kt:391` (inside `if (items.size > adaptiveRowsPerPage)` vertical-scroll overflow branch)
   - `HomeArticleRows.kt:412` (inside `FixedSlotRowPage`)

### 6.3 `ArticleRow` Placement & `HomeFaviconBadge` (`HomeFaviconBadge.kt`)

- In `ArticleRow` (`HomeArticleRows.kt`), add defaulted params `favicon: FaviconBitmap? = null`, `faviconMonogram: FaviconMonogram? = null`, `nonEInkMode: Boolean = false` and place `HomeFaviconBadge` first in the metadata `Row`:
  ```kotlin
  Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
  ) {
      Row(
          modifier = Modifier.weight(1f),
          verticalAlignment = Alignment.CenterVertically,
      ) {
          if (doc.isArticle) {
              HomeFaviconBadge(
                  favicon = favicon,
                  monogram = faviconMonogram ?: FaviconKeyResolver.resolveMonogram(doc),
                  nonEInkMode = nonEInkMode,
              )
              Spacer(modifier = Modifier.width(6.dp))
          }
          if (doc.isFavorite) {
              HeartGlyph(
                  filled = true,
                  color = colors.accent,
                  modifier = Modifier.size(11.dp),
                  contentDescription = "Favorite",
              )
              Spacer(modifier = Modifier.width(5.dp))
          }
          SourceAndDetailText(
              source = meta.source,
              detailSuffix = meta.detailSuffix,
              style = metaTextStyle,
              modifier = Modifier.weight(1f, fill = false),
          )
      }
      // right-aligned dateLabel
  }
  ```
- Create `reader/app/src/main/kotlin/com/epod/reader/ui/components/HomeFaviconBadge.kt` (`18.dp × 18.dp`, decorative `contentDescription = null`), driven by pure helper `resolveFaviconBadgeVisualSpec(hasBitmap: Boolean, needsLightPlateOnDark: Boolean = false, nonEInkMode: Boolean, colors: EInkColors)`:

| Theme Mode | Loaded Bitmap (`bitmap != null`) | Monogram Fallback (`bitmap == null`) |
|---|---|---|
| **E-Ink Day & E-Ink Night** (`!nonEInkMode`) | `18.dp` `.mono.png` (`RGB_565`), sharp `RectangleShape`, `plateColor = null`, `borderColor = null`, `insetDp = 0.dp`, `ContentScale.Fit` (no outer white frame; `.mono.png` already composites transparency over `#FFFFFF`, zero inversion) | `18.dp` `RectangleShape`, `plateColor = if (colors.isNightMode) colors.surface else colors.background`, `borderColor = colors.border` (`1.dp`), `insetDp = 0.dp`, `ContentScale.Fit`, centered `colors.ink` letter or `Canvas` glyph |
| **Non-E-Ink Light** (`WHITE`, `LIGHT_GRAY`, `SEPIA`) | `18.dp` `.color_icon.png` (`ARGB_8888`), unmasked `RectangleShape`, `plateColor = null`, `borderColor = null`, `insetDp = 0.dp`, `ContentScale.Fit` (native uncropped icon shape) | `18.dp` `RoundedCornerShape(4.dp)`, `plateColor = colors.surfaceSubtle`, `borderColor = colors.border` (`1.dp`), `insetDp = 0.dp`, `ContentScale.Fit`, centered `colors.ink` letter or `Canvas` glyph |
| **Non-E-Ink Dark** (`BLACK`, `DARK_GRAY`, `NAVY`, `!needsLightPlateOnDark`) | `18.dp` `.color_icon.png` (`ARGB_8888`), unmasked `RectangleShape`, `plateColor = null`, `borderColor = null`, `insetDp = 0.dp`, `ContentScale.Fit` (native uncropped icon shape) | `18.dp` `RoundedCornerShape(4.dp)`, `plateColor = colors.surfaceSubtle`, `borderColor = colors.border` (`1.dp`), `insetDp = 0.dp`, `ContentScale.Fit`, centered `colors.ink` letter or `Canvas` glyph |
| **Non-E-Ink Dark** (`BLACK`, `DARK_GRAY`, `NAVY`, `needsLightPlateOnDark`) | `18.dp` `RoundedCornerShape(4.dp)`, `plateColor = DayEInkColors.background` (`#FFFFFF`), `borderColor = null`, `insetDp = 2.dp`, `ContentScale.Fit` (adaptive rounded light backing for dark transparent glyphs; zero border/shadow/inversion) | — |

- **Exact Compose Modifier Order**:
  Let `spec.shape` be `RectangleShape` for unmasked bitmaps and E-Ink monograms, and `RoundedCornerShape(4.dp)` for Non-E-Ink dark `#FFFFFF` plates (`needsLightPlateOnDark == true`) and Non-E-Ink monograms. Apply modifiers in exact order so rounded clips never leak square backgrounds or clipped borders:
  `Modifier.size(18.dp).clip(shape)` → `.then(if (spec.plateColor != null) Modifier.background(spec.plateColor, shape) else Modifier)` → `.then(if (spec.borderColor != null) Modifier.border(1.dp, spec.borderColor, shape) else Modifier)` → `.padding(spec.insetDp)`, passing `contentScale = spec.contentScale` to `Image(...)`.
- **Font-Scale Safety inside `18.dp × 18.dp`**:
  Use `dp`-locked text sizing so accessibility `fontScale >= 1.35f` never overflows the `18.dp` box:
  ```kotlin
  val density = LocalDensity.current
  val monogramFontSize = with(density) { 12.dp.toSp() }
  val monogramLineHeight = with(density) { 13.dp.toSp() }
  ```
  with `PlatformTextStyle(includeFontPadding = false)`, `FontWeight.Bold`, `maxLines = 1`.
- **Fallback Glyph (`monogram.letter == null`) `Canvas` Geometry**:
  Inside the `18.dp` box (stroke = `1.25.dp.toPx()` in `colors.ink`, `StrokeCap.Round`, `StrokeJoin.Round`), draw a crisp rectangular document outline (`topLeft = (w * 0.18f, h * 0.14f)`, `size = (w * 0.64f, h * 0.72f)`, `cornerRadius = w * 0.07f`, `style = Stroke(width = strokePx)`) with two horizontal content lines inside (`(w * 0.32f, h * 0.39f) → (w * 0.68f, h * 0.39f)` and `(w * 0.32f, h * 0.57f) → (w * 0.68f, h * 0.57f)`). Zero emoji or external font glyphs.
- **Previews**:
  Update `@Preview` coverage in `HomeArticleRows.kt` / `HomeFaviconBadge.kt` (`320 × 437 dp` Kompakt previews + badge row previews covering unmasked native-shape icon, transparent dark-ink icon with `needsLightPlateOnDark = true`, monogram, and Canvas glyph across E-Ink Day, E-Ink Night, Non-E-Ink `LightColorTheme.SEPIA` with `fontScale = 1.35f`, and Non-E-Ink `DarkColorTheme.NAVY`).

---

## 7. Implementation Split, File Manifest, Test Matrix & Verification Gates

### 7.1 File Manifest (All Inside `reader/app/` + Docs)

**New Source Files (`reader/app/src/main/kotlin/com/epod/reader/`):**
1. `data/FaviconKeyResolver.kt` — `FaviconSource` (`RemoteUrl`, `GoogleFaviconHost`), `FaviconMonogram`, `FaviconSpec`, `FaviconKeyResolver`.
2. `data/IcoDecoder.kt` — `IcoDecodedFrame`, `IcoDecoder` (pure-Kotlin ICO + BMP DIB + AND-mask parser, `DEFAULT_TARGET_SIZE_PX = 64`).
3. `data/FaviconImageTranscoder.kt` — `FaviconBitmap(bitmap, needsLightPlateOnDark)`, `FaviconImageTranscoder` (bounds-checked raster + ICO decode, aspect downscale `<= 64×64`, E-Ink `.mono.png` & Non-E-Ink `.color_icon.png` lossless PNG encoder, decoders, and off-Main dark-plate heuristic).
4. `data/FaviconCacheRepository.kt` — `FaviconCacheRepository` (`filesDir/favicons/`, `1 MB` RAM LRU storing `FaviconBitmap`, single-flight cancellation-isolated `Deferred`, `Semaphore(4)`, Google `nxdomain.invalid` 30-day probe, `.fail` 24h vs transient 60s reconnect-cleared cooldown, `1,000`-file disk LRU eviction, orphan pruning, bounded sync prefetch).
5. `ui/components/HomeFaviconBadge.kt` — `HomeFaviconBadge`, theme-spec helper `resolveFaviconBadgeVisualSpec`, `Canvas` fallback glyph, and badge `@Preview`s.

**Modified Source Files (`reader/app/src/main/kotlin/com/epod/reader/`):**
1. `data/AppPreferences.kt` — `getGoogleDefaultFaviconSha256()`, `getGoogleDefaultFaviconCheckedAtMs()`, `setGoogleDefaultFaviconCache(...)` + `SharedPrefsAppPreferences` keys.
2. `data/ContentDownloadManager.kt` — optional `faviconCacheRepository: FaviconCacheRepository? = null`, defaulted 6th field `StorageStats.faviconBytes: Long = 0L`, `clearAllLocalFiles()` cleanup.
3. `data/SyncCoordinator.kt` & `data/SyncMutationDelegate.kt` — optional `faviconCacheRepository` + `prefetchScope`, `dispatchOrphanFileCleanup(..., pruneFavicons = false)`, synchronous legacy wipe in `ensureIntegrity()`, synchronous `syncTabInternal()` / `disconnectTabInternal()` / `purgeRemoteDeletedDocument()` / `clearUnpinnedCache()` pruning with `preserveEpochAfter`, GReader `401` cooldown clear on `FEED` sync, and non-blocking sync-time prefetch (`MAX_SYNC_FAVICON_PREFETCH = 40`) on `prefetchScope` outside `tabSyncMutexes` / `outboxDbMutex`.
4. `AppContainer.kt` — construct `faviconCacheRepository`, `favicons/` `mkdirs()` in `prewarmAsync()`, wire into `ContentDownloadManager`, `SyncCoordinator` (`prefetchScope = appScope`), and `ReaderViewModel.Factory`.
5. `ui/ReaderUiModels.kt` & `ui/ReaderViewModel.kt` — `ReaderUiState.faviconCacheVersion`, optional `faviconCacheRepository`, `cacheVersionFlow` collection, `peekCachedFavicon`, `loadFaviconBitmap`, `loadFaviconsForPage` (returning `FaviconBitmap?`).
6. `MainActivity.kt` — pass `faviconCacheVersion` and favicon callbacks from `ReaderViewModel` to `HomeScreen`.
7. `ui/components/EInkFormatters.kt` — append `" · icons %.1f MB"` inside the parenthetical of `formatStorageSummary(stats)` when `stats.faviconBytes > 0L`.
8. `ui/screens/HomeScreen.kt` & `ui/screens/HomeArticleRows.kt` *(plus `HomeBannersAndBars.kt` preview source-compatibility via defaults)* — page-batch `LaunchedEffect` in `ArticleRowPage`, `ScrollableArticleRow` `remember + LaunchedEffect` in `nonEInkMode` `EInkScrollableList`, `HomeFaviconBadge` in `ArticleRow`, `Modifier.weight(1f, fill = false)` on `SourceAndDetailText`, Kompakt previews.

**Modified Test & Doc Files:**
1. `reader/app/src/test/kotlin/com/epod/reader/testutil/ReaderTestFakes.kt` (`InMemoryAppPreferences` Google probe methods + `TestSyncHarness` `faviconCacheRepository`), `ReaderBackendTestFakes.kt` (`FakeAssetDownloader.statusException` mapping `status in 400..499` excluding `401`/`429` to `BackendException.PermanentProtocol`, matching `OkHttpAssetDownloader.kt:389-396`), `ReaderViewModelTestFixtures.kt`, and `ui/components/EInkFormattersTest.kt` (`faviconBytes > 0L` case).
2. New tests listed in §7.3.
3. `reader/AGENTS.md` (checks 1:1 `.kt` parity for **both** `reader/app/src/main/kotlin` and `reader/app/src/test/kotlin` under `6,000` B) and `reader/README.md` (mention automatic source favicons & monogram fallback on `Feed`/`Later`/`Archive` rows).

### 7.2 Recommended Hybrid Implementation Split

Execute sequentially on a dedicated feature branch off `main`:
1. **Run 1 (`Model: "inherit"`) — Core Engine, Security, Caching & Sync**:
   - `FaviconKeyResolver.kt`, `IcoDecoder.kt`, `FaviconImageTranscoder.kt`, `FaviconCacheRepository.kt`, `AppPreferences.kt`, `ContentDownloadManager.kt`, `SyncCoordinator.kt`, `SyncMutationDelegate.kt`, `AppContainer.kt`, `EInkFormatters.kt`, `ReaderTestFakes.kt`, `ReaderBackendTestFakes.kt`.
   - Unit tests: `IcoDecoderTest`, `FaviconKeyResolverTest`, `FaviconImageTranscoderTest`, `FaviconCacheRepositoryTest`, `SyncCoordinatorFaviconTest`, `AppPreferencesFormattingTest` (Google probe keys), `EInkFormattersTest` (favicon storage summary).
2. **Run 2 (`Model: "flash"`) — UI, Theme Rendering, ViewModel Wiring & Docs**:
   - `HomeFaviconBadge.kt`, `ReaderUiModels.kt`, `ReaderViewModel.kt`, `MainActivity.kt`, `HomeScreen.kt`, `HomeArticleRows.kt`, `ReaderViewModelTestFixtures.kt`.
   - Unit tests: `ReaderViewModelFaviconTest`, `HomeArticleRowsFaviconTest` + Kompakt `@Preview`s.
   - Sync `reader/AGENTS.md` (keeping `< 6,000 B`), `reader/README.md`, `multi-backend-architecture.md`, and `stage3-favicons.md`, then run `./scripts/check-docs.sh` and full Gradle verification.

### 7.3 Unit Test Matrix (JVM JUnit4, `isReturnDefaultValues = true`)

| Suite | Required Scenarios & Assertions |
|---|---|
| `IcoDecoderTest` | • `ICONDIR` validation: rejects `reserved != 0`, `type == 2` (CUR), `count == 0`, `count > 64`, truncated directory, `Int32` offset+size overflow<br>• Frame scoring prefers `64px` (`>= 64` smallest over `< 64`, higher bpp tie-break) and falls back to 2nd valid entry when 1st entry payload is corrupted<br>• Embedded PNG slice returns `EncodedPng`<br>• DIB (`biSize in {40, 52, 56, 108, 124}`, `BI_RGB` + `32`-bpp `BI_BITFIELDS`): `1/4/8/24/32 bpp`, `biClrUsed <= (1 shl biBitCount)` + OOB palette index safety, bottom-up & negative top-down `biHeight`, `width = 0 → 256`, row-aligned double-height XOR+AND, 32-bit embedded non-zero alpha vs 32-bit all-zero alpha falling back to 1-bit AND mask<br>• Rejects `> 512 × 512` before pixel allocation; `<svg>`/`<?xml>`/`<!DOCTYPE` returns `null` |
| `FaviconKeyResolverTest` | • Excludes `DocumentKinds.BOOK`; supports `FEED`/`LATER`/`ARCHIVE`<br>• Tier 1 URL sanitization (`http`/`https` only, rejects `file:`/`data:`/`javascript:` and non-empty URL userinfo, strips `#fragment`), rejects private/local IPs on Readwise/Feedbin, allows GReader local origin flag, sets `includeAccountAuthIfSameOrigin` strictly for `GREADER`<br>• Tier 2 host fallback `normalizePublicFallbackHost(feedHomeUrl) ?: normalizePublicFallbackHost(sourceUrl)` (private/`.local`/`read.readwise.io` `feedHomeUrl` falls back to public `sourceUrl`), builds `https://www.google.com/s2/favicons?domain=<host>&sz=64` with `"gfav:<host>"` key, IDN `USE_STD3_ASCII_RULES` (`münchen.de` → `xn--mnchen-3ya.de`) + punycode TLDs (`xn--...`), rejects IPv4/IPv6/single-label/`.local`/`.lan`/`.home`/`.internal`/`.localhost`/`.arpa`/`.test`/`.invalid`/`.localdomain`/`.onion`/`.example`, rejects `readwise.io`/`*.readwise.io` on `READWISE` docs<br>• Tier 3 monogram: NFD accent strip (`Échos` → `'E'`), skips generic `"Article"`/`"Feed"` when host present, avoids `'X'` from `xn--` punycode when human host has no ASCII alnum (`letter = null` fallback glyph) |
| `FaviconImageTranscoderTest` | • Rejects `> 256 KB` and `> 512 × 512` bounds<br>• `isLikelySupportedPayload` validates raster `1..512`, `"BM"` BMP `1..512`, and decodable ICO frames while rejecting HTML/SVG/oversized inputs<br>• Pure-Kotlin `scaleArgbPixels` preserves aspect ratio `<= 64 × 64` (leaves `<= 64` unscaled)<br>• Pure-Kotlin `convertArgbToMonochrome` composites semi-transparent pixels over `#FFFFFF` and maps Rec. 601 + `sCurveLut` accurately<br>• `needsLightPlateOnDark` triggers for transparent dark-ink icons and stays `false` for opaque, bright, or vivid icons |
| `FaviconCacheRepositoryTest` | • Tier 1 → Tier 2 (`MockWebServer`/fake `AssetDownloader`) → `null` fallback; cross-account GReader local-origin isolation (`isSameOrigin` against `account.credentials.serverBaseUrl`)<br>• GReader same-origin `includeAccountAuthIfSameOrigin = true` on Tier 1 and `false` on Tier 2; GReader `401` uses `60s` transient cooldown (no `.fail`), clears on `clearGReaderAuthCooldowns(AccountId)`, allows `peekCachedBitmap` to hit `tier2` in RAM during Tier 1 cooldown, falls back to Tier 2 if public<br>• Google probe hits `/s2/favicons?domain=nxdomain.invalid&sz=64` once (`googleProbeMutex` single-flight), verifies `isLikelySupportedPayload` + `faviconTranscoder != null`, caches SHA-256 + timestamp for `30d`, uses `24h` backoff on HTTP `4xx`/HTML without overwriting valid SHA-256, rejects matching placeholder globe and writes `24h` `.fail` for host<br>• Offline, `5xx`, `429`, & `IOException` **never** write `.fail` markers while HTTP `410` (and other non-`401`/`429` `4xx`) **writes** `.fail`; transient `60s` cooldown auto-clears when `FakeNetworkMonitor` transitions `false → true`<br>• Caller `CancellationException` on 1 of 2 waiters does **not** cancel shared `backgroundScope` `Deferred`, and immediate caller cancellation after `self.start()` does **not** leak `inFlight`<br>• `clearCache()` increments `cacheGeneration`, clears RAM/cooldowns/stale `inFlight`, and prevents in-flight resurrection; deterministic disk LRU enforces `<= 1,000` files on every overflow; `pruneOrphanedFavicons` syncs RAM + failure sets & obeys `preserveEpochAfter` under frozen `nowMs`; offline sibling fallback serves opposite-mode file cleanly |
| `SyncCoordinatorFaviconTest` | • `FEED`/`LATER` sync launches non-blocking prefetch on `prefetchScope` (cancelling prior job on re-sync or `disconnectTab`) for up to `40` unique `stableBatchKey` specs in Home order even when `wifiOnlyDownloads = true` on metered cellular<br>• `disconnectTab(FEED)` preserves `gfav:<host>` icons still referenced by `LATER` while pruning `FEED`-only `greader:<accountId>:...` files; `purgeRemoteDeletedDocument(docId, ...)` prunes orphaned favicons cleanly<br>• `clearUnpinnedCache()` clears `.fail` markers/cooldowns + `FEED`/`ARCHIVE` icons while keeping pinned `LATER` icons; `ensureIntegrity()` legacy wipe clears cleanly while async `dispatchOrphanFileCleanup(..., pruneFavicons = true)` preserves concurrent writes via `preserveEpochAfter` |
| `ReaderViewModelFaviconTest` | • `peekCachedFavicon` hits RAM synchronously without I/O; `loadFaviconsForPage` deduplicates shared `stableBatchKey`s; `Books` ignored; `cacheVersionFlow` drives `ReaderUiState.faviconCacheVersion`<br>• `DevSettings` `StorageStats` + `clearUnpinnedCache()` updates `faviconBytes` cleanly |
| `HomeArticleRowsFaviconTest` | • Pure theme-visual resolver tests (`resolveFaviconBadgeVisualSpec`) across all 8 themes (`DayEInkColors`, `NightEInkColors`, `LightColorTheme.*`, `DarkColorTheme.*`) verifying unmasked `RectangleShape` + `ContentScale.Fit` for loaded bitmaps in E-Ink Day/Night and Non-E-Ink Light/Dark (`!needsLightPlateOnDark`), `RoundedCornerShape(4.dp)` + `#FFFFFF` plate (`2.dp` inset, `borderColor = null`, `ContentScale.Fit`) when `needsLightPlateOnDark == true` in Non-E-Ink Dark, `RoundedCornerShape(4.dp)` vs `RectangleShape` monograms, and zero photo inversion<br>• `dp`-locked `12.dp`/`13.dp` monogram font calculation invariance across `fontScale = 1.0f / 1.35f / 2.0f`<br>• `HomeLayoutMetrics` row-height invariants unchanged |

### 7.4 Verification Commands

Run after each stage and before merging into `main`:

```bash
# 1. Docs, 6,000-byte AGENTS.md cap, 1:1 Kotlin parity, and Settings EInkDivider guard
./scripts/check-docs.sh

# 2. core-eink regression check (must remain 100% untouched & green)
cd core-eink && JAVA_HOME=/tmp/android-toolchain/jdk17 ANDROID_HOME=/tmp/android-toolchain/android-sdk PATH="/tmp/android-toolchain/jdk17/bin:$PATH" ./gradlew testDebugUnitTest lintDebug

# 3. reader (:reader-backends JVM tests + :app unit tests + lint + release R8 build)
cd reader && JAVA_HOME=/tmp/android-toolchain/jdk17 ANDROID_HOME=/tmp/android-toolchain/android-sdk PATH="/tmp/android-toolchain/jdk17/bin:$PATH" ./gradlew :reader-backends:test testDebugUnitTest lintDebug assembleRelease

# 4. podcasts regression check
cd podcasts && JAVA_HOME=/tmp/android-toolchain/jdk17 ANDROID_HOME=/tmp/android-toolchain/android-sdk PATH="/tmp/android-toolchain/jdk17/bin:$PATH" ./gradlew testDebugUnitTest lintDebug
```
