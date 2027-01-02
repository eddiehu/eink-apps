# Core Common (`:core-common`, `com.epod.common`)

Pure-JVM Kotlin library shared by `reader`, `reader/backends`, `podcasts`, and `camera` (zero Android UI or Room dependencies).

## Map (`core-common/src/main/kotlin/com/epod/common/`)
- `HostGuardUtils.kt`: Hostname & IP classification (`isLocalOrPrivateHost`, `isLocalOrPrivateInetAddress`, strict IPv4/IPv6/loopback/link-local/RFC1918/CGNAT checks).
- `TransportGuardPrimitives.kt`: `PublicOnlyGuardedDns` (pre-connect SSRF DNS filter) and OkHttp peer `InetAddress` / redirect inspection primitives.
- `BoundedResponseReader.kt`: `BoundedResponseReader` and `ResponseTooLargeException` enforcing streaming byte ceilings on OkHttp `ResponseBody`.
- `HtmlEntities.kt`: Named and numeric HTML entity decoding.
- `UrlRedactor.kt`: `redactUrlForError` stripping userinfo, query parameters, and fragments before logging or surfacing errors.
- `test/`: `CoreCommonTest.kt`, `TransportGuardPrimitivesTest.kt`.

## Invariants
- Keep `:core-common` pure JVM (no Android framework imports) so `:reader-backends` and CLI tools can depend on it directly.
- Never attach `PublicOnlyGuardedDns` to clients that intentionally allow authorized LAN/local origins (e.g., Reader GReader/Miniflux); use it only on strict public-HTTPS clients (e.g., Podcasts).
- Redact URLs via `redactUrlForError` before throwing or logging network errors so tokens/credentials never leak.
- Verify: `./scripts/verify.sh reader --unit --tests 'com.epod.common.*'`
