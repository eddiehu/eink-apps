# eink-apps

Minimal, high-contrast Android apps engineered for **Mudita Kompakt** (4.3" Carta 1300 E-Ink `480 × 800 px`, MuditaOS K / API 31, zero Google Mobile Services) and compatible Android E-Ink devices (`minSdk = 28`, `targetSdk = 34`).

## Apps

| App | Package | Status | Summary |
| :--- | :--- | :--- | :--- |
| [`core-common/`](./core-common/) | `com.epod.common` | Active | Pure-JVM shared security & parsing library (SSRF/host guards, bounded response reader, HTML entities, URL redactor) |
| [`core-eink/`](./core-eink/) | `com.epod.eink` | Active | Shared composite Android library (E-Ink theme, primitives, glyphs, Settings/Dev Settings scaffolds, security, storage, monochrome artwork) |
| [`podcasts/`](./podcasts/) | `com.epod.podcasts` | Active | Pocket Casts Up Next queue player with auto-downloads, Media3 background audio, and 3-tier chapters/show notes |
| [`reader/`](./reader/) | `com.epod.reader` | Active | Multi-backend RSS, Read-Later & Books e-reader (Readwise, Feedbin v2, Google Reader API, Miniflux) with native `StaticLayout` pagination, EPUB support, Gemini X-Ray book indexing, and reading telemetry |
| [`camera/`](./camera/) | `com.epod.camera` | Active | Point-and-shoot film-simulation camera (5 stocks, instant raw queue, GLES 3.0 / tiled CPU LUT development to `DCIM/Film/`, paged E-Ink gallery) |
| [`kompakt-utilities/`](./kompakt-utilities/) | `com.epod.utilities` | Active | Zero-dependency (~112 KB APK) Kompakt companion: File Transfer (Wi-Fi / hotspot QR + Text Drop), Quick Brightness (`1–255` long-press Back sheet), Screen Sleep (`60s–10m` lock overlay), Wi-Fi Sleep, and Notification Log |
| [`music/`](./music/) | `com.epod.music` | Planned | Lightweight streaming music player placeholder |

## Shared E-Ink Principles

- **Strict 2-Token Palette**: Pure `#FFFFFF` and `#000000` Day/Night themes with zero animations, zero ripples, and zero overscroll glow.
- **Carta 1300 Monochrome Artwork (`RGB_565`)**: Composites alpha over white, applies Rec. 601 luminance + a smoothstep S-curve tuned for 16-gray panels, caches `.v2.png` assets, and never photo-inverts covers or images in Night Mode.
- **Awake-Only `0 Hz` Cadence**: Screen-off UI polling and cursor blink coroutines drop to `0 Hz` to preserve E-Ink battery life.
- **Unified Signing & Themeable Icons**: Local `adb` builds and GitHub Releases share the `epod` keystore so Obtainium updates and local sideloads never clash, and each app includes a White/Black launcher icon toggle in Settings.

## Quick Start

```bash
# Build, install, and launch over USB / Wi-Fi / Tailscale adb
./podcasts/scripts/adb-deploy.sh [--debug] [ip:port]
./reader/scripts/adb-deploy.sh [--debug] [ip:port]
./camera/scripts/adb-deploy.sh [--debug] [ip:port]
./kompakt-utilities/scripts/adb-deploy.sh [ip:port]

# Trigger a GitHub Actions Obtainium release
./podcasts/scripts/publish-release.sh [version]
./reader/scripts/publish-release.sh [version]
./kompakt-utilities/scripts/publish-release.sh [version]

# Run unit tests, Android lint, and Roborazzi screenshots locally
./scripts/verify.sh core-eink
./scripts/verify.sh reader --unit --lint --screenshots
./scripts/verify.sh all
./scripts/check-docs.sh
```
