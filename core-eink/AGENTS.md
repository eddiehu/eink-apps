# Core E-Ink (`:core-eink`, namespace `com.epod.eink`) Agent Instructions

Shared Android library (`include(":core-eink")` with `projectDir = file("../core-eink")` in `reader/` and `podcasts/`, plus standalone `core-eink/gradlew`) shared across `reader/`, `podcasts/`, and future `music/`.

## Module Map (`core-eink/src/`)
- `main/kotlin/com/epod/eink/`:
  - `artwork/`: `ImageHeaderSniffer.kt`, `MonochromeLuminanceConverter.kt`, `MonochromeArtworkCache.kt`.
  - `preview/`: `KompaktPreviewSpec.kt` (`KompaktPreviewMode`, `KompaktViewportSpec`, `computeKompaktViewport`, summary formatters).
  - `security/`: `EncryptedSharedPreferencesFactory.kt` (Keystore corruption recovery + `EphemeralMemorySharedPreferences` fallback).
  - `storage/`: `BoundedMemoryCache.kt`, `SafeKey.kt`.
  - `system/`: `LauncherIconManager.kt`, `NetworkMonitor.kt` (`NetworkState`, `AndroidNetworkMonitor`), `PerformanceDiagnostics.kt` (`ColdStartTracker`, `PerformanceSnapshot`).
  - `ui/theme/`: `EInkTheme.kt` (`NightModeSetting`, `EInkColors`, `DayEInkColors`, `NightEInkColors`, `LocalEInkColors`, `EInkTypography`, `rememberIsNightMode`, `EInkTheme`).
  - `ui/components/`: `EInkPrimitives.kt` (`rememberIsScreenInteractive`, `computePagerBarReserveDp`, `eInkClickable`, swipe modifiers, `EInkButton`, `EInkIconButton`, `EInkBackButton`, `EInkTopBar`, `EInkCollapseTitle`, `EInkCollapseTopBar`, `EInkSegmentedToggle`, `EInkPagerBar`, `EInkSeekBar`, `InstantPageFlipContainer`, `EInkPagedContainer` off-main `produceState`), `EInkTextField.kt`, `EInkPagination.kt` (`paginateItemsByHeight`), `EInkScrollable.kt` (`NON_EINK_POLL_INTERVAL_MS`, `eInkPollIntervalMs`, `eInkPullToRefresh`, `EInkScrollableList` with `isLoadingMore` & `footerContent`, `EInkScrollableGrid`), `EInkIcons.kt` (`SettingsGearGlyph`, `CheckmarkGlyph`, `ChevronGlyph`, `BackArrowGlyph`, `VerticalChevronGlyph`, `PlayPauseGlyph`, `DownloadArrowGlyph`, `PendingCircleGlyph`), `KompaktPreview.kt` (`LocalKompaktViewportSpec`, `KompaktPreviewContainer`), `EInkSettingsScaffold.kt` (`EInkSettingSection`, `SettingsVerticalRhythm`, `computeSettingsVerticalRhythm`, `shouldStackAppearanceRow`, `formatPerformanceSummary`, `EInkSettingsScaffold`, `EInkDevSettingsScreen`).
- `test/kotlin/com/epod/eink/`: `artwork/MonochromeArtworkAndHeaderSnifferTest.kt`, `preview/KompaktPreviewSpecTest.kt`, `security/EncryptedSharedPreferencesFactoryTest.kt`, `storage/SafeKeyAndBoundedMemoryCacheTest.kt`, `system/LauncherIconManagerTest.kt`, `system/PerformanceAndNetworkTest.kt`, `ui/components/EInkPaginationTest.kt`, `ui/components/EInkScrollableTest.kt`, `ui/components/EInkSettingsScaffoldTest.kt`, `ui/theme/NightModeSettingTest.kt`.

## Shared Library Invariants
- **Zero Material / AppCompat**: Build UI strictly on `androidx.compose.foundation` (`BasicText`, `Box`, `Row`, `Column`, `Canvas`), strict `#FFFFFF`/`#000000` palette, `LocalOverscrollConfiguration provides null`, and `eInkClickable` (`indication = null`).
- **Auto Night Mode (`NightModeSetting` + `EInkTheme`)**: Persist `NightModeSetting` (`AUTO`/`OFF`/`ON`, default `AUTO`) via `NightModeSetting.readFromPrefs` / `writeToPrefs` (migrates legacy boolean `night_mode`). Wrap app shells in `EInkTheme(nightModeSetting)` (`rememberIsNightMode` resolves `AUTO` against `isSystemInDarkTheme()`), read `EInkTheme.colors.isNightMode` for system bars, and add `android:configChanges="uiMode"` on `MainActivity`.
- **Settings Layout (`EInkSettingsScaffold`)**: Renders full-width `NIGHT MODE` (`Auto` / `Off` / `On`) above `APP ICON` + optional `NON E-INK MODE` (`Off` / `On`) side-by-side when `twoColumnAppearanceRow = true`; never insert horizontal `EInkDivider`s between Settings or Dev Settings sections, and always keep `Dev Settings` pinned as the last item in `EInkSettingsScaffold`.
- **Artwork Transcoding & Caching (`MonochromeLuminanceConverter`, `MonochromeArtworkCache`)**: `transcodeToMonochromePng` (`.v2.png`) and `transcodeToColorPng` (`.color.png`) composite alpha over white and decode to `RGB_565`. `MonochromeArtworkCache` owns the `4 MB` `BoundedMemoryCache`, `Mutex`, `artworkGeneration` invalidation on `clearCache`, `CancellationException` rethrow, `16 MB` bounded disk reads, offline `!colorMode` sibling fallback, and orphan pruning.
- **Launcher Icon Switching (`LauncherIconManager`)**: Uses atomic `PackageManager.setComponentEnabledSettings` on API 33+ and enable-before-disable sequential calls on API 28–32 (`DONT_KILL_APP`).
- **Ephemeral Auth Fallback**: `EncryptedSharedPreferencesFactory` must never fall back to plaintext disk prefs—use `EphemeralMemorySharedPreferences` when Keystore recovery fails.
- **Standalone Verification**:
  ```bash
  cd core-eink && JAVA_HOME=/tmp/android-toolchain/jdk17 ANDROID_HOME=/tmp/android-toolchain/android-sdk PATH="/tmp/android-toolchain/jdk17/bin:$PATH" ./gradlew testDebugUnitTest lintDebug
  ```
