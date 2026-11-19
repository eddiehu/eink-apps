# Music (`com.epod.music`) Agent Instructions

- **Status**: Planned placeholder (`music/` currently contains only `README.md`; no Gradle project or Kotlin sources exist yet).
- **Target Hardware**: Mudita Kompakt (`480 × 800 px` Carta 1300 E-Ink, `240 dpi` / `320 × 533 dp`, MuditaOS K / API 31, `minSdk = 28`, `targetSdk = 34`, zero GMS).

## Bootstrap Blueprint (When Scaffolding `music/`)
- **Build & Tooling**: Mirror `podcasts/` Gradle 8.9 / AGP 8.5.2 / Kotlin 2.0.21 (`libs.versions.toml` with `android-library`, shared `epod` keystore signing config for `debug` and `release`, `baseline-prof.txt` + `androidx.profileinstaller`, `isReturnDefaultValues = true`), and wire `include(":core-eink")` (`project(":core-eink").projectDir = file("../core-eink")`) in `settings.gradle.kts` + `implementation(project(":core-eink"))` in `app/build.gradle.kts` instead of copying shared files.
- **UI & Artwork**: Reuse `:core-eink` (`EInkTheme`, `EInkPrimitives`, `EInkIcons`, `KompaktPreviewContainer`, `EInkSettingsScaffold`, `EInkDevSettingsScreen`, `MonochromeLuminanceConverter`, `ImageHeaderSniffer`, `BoundedMemoryCache`, `LauncherIconManager`, `SafeKey`, `PerformanceDiagnostics`, `EncryptedSharedPreferencesFactory`), keeping only app-specific `MonochromeArtworkRepository`, `EInkFormatters`, and screens in `music/`.
- **Auth & Playback**: Wrap `EncryptedSharedPreferencesFactory` in `AuthStore`, mirror `PlaybackService` (Media3 `ExoPlayer`, `C.WAKE_MODE_NETWORK`, silent `IMPORTANCE_LOW` notification, `BatteryOptimizationHelper` for DuraSpeed), `0 Hz` screen-off UI cadence, and `prewarmAsync()` + `reportFullyDrawn()`.
- **Ops & CI**: Add `music/scripts/{adb-common.sh,adb-deploy.sh,perf-check.sh,publish-release.sh}` and `.github/workflows/{music-ci.yml,release-music.yml}` following `.agents/skills/epod-device-ops/SKILL.md`.
