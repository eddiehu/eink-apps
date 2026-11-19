# Music (`com.epod.music`) Agent Instructions

- **Status**: Planned placeholder (`music/` currently contains only `README.md`; no Gradle project or Kotlin sources exist yet).
- **Target Hardware**: Mudita Kompakt (`480 × 800 px` Carta 1300 E-Ink, `240 dpi` / `320 × 533 dp`, MuditaOS K / API 31, `minSdk = 28`, `targetSdk = 34`, zero GMS).

## Bootstrap Blueprint (When Scaffolding `music/`)
- **Build & Tooling**: Mirror `podcasts/` Gradle 8.9 / AGP 8.5.2 / Kotlin 2.0.21 (`libs.versions.toml`, shared `epod` keystore signing config for `debug` and `release`, `baseline-prof.txt` + `androidx.profileinstaller`, `isReturnDefaultValues = true`).
- **UI & Artwork**: Copy/share `EInkTheme` (strict 2-token `#FFFFFF`/`#000000`, `LocalOverscrollConfiguration provides null`), `EInkPrimitives` (`eInkClickable` with `indication = null`, `InstantPageFlipContainer`), `EInkIcons` (`Canvas` glyphs), `EInkFormatters`, `KompaktPreviewContainer`, `MonochromeArtworkRepository` (`RGB_565` S-curve LUT `.v2.png`, non-inverted in Night Mode), `LauncherIconManager` (White/Black `<activity-alias>` toggle), and `SafeKey`.
- **Auth & Playback**: Mirror `AuthStore` (`EncryptedSharedPreferences` + Keystore recovery + `EphemeralMemorySharedPreferences` fallback), `PlaybackService` (Media3 `ExoPlayer`, `C.WAKE_MODE_NETWORK`, silent `IMPORTANCE_LOW` notification, `BatteryOptimizationHelper` for DuraSpeed), `0 Hz` screen-off UI cadence, and `PerformanceDiagnostics` (`prewarmAsync()` + `reportFullyDrawn()`).
- **Ops & CI**: Add `music/scripts/{adb-common.sh,adb-deploy.sh,perf-check.sh,publish-release.sh}` and `.github/workflows/{music-ci.yml,release-music.yml}` following `.agents/skills/epod-device-ops/SKILL.md`.
