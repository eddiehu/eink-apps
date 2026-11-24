# Core E-Ink (`:core-eink`, namespace `com.epod.eink`) Agent Instructions

Shared lib (`:core-eink` in `reader/` & `podcasts/`, standalone `core-eink/gradlew`).

## Module Map (`core-eink/src/`)
- `main/kotlin/com/epod/eink/`:
  - `artwork/`: `ImageHeaderSniffer.kt`, `MonochromeLuminanceConverter.kt`, `MonochromeArtworkCache.kt`.
  - `preview/`: `KompaktPreviewSpec.kt` (`KompaktPreviewMode`, `KompaktViewportSpec`, `computeKompaktViewport`).
  - `security/`: `EncryptedSharedPreferencesFactory.kt` (Keystore recovery + `EphemeralMemorySharedPreferences` fallback).
  - `storage/`: `BoundedMemoryCache.kt`, `SafeKey.kt`.
  - `system/`: `LauncherIconManager.kt` (`LauncherIconStyle`, `DeferredLauncherIconCoordinator`, `LauncherIconManager`), `NetworkMonitor.kt` (`NetworkState`, `AndroidNetworkMonitor`), `PerformanceDiagnostics.kt` (`ColdStartTracker`, `PerformanceSnapshot`).
  - `ui/theme/`: `EInkTheme.kt` (`NightModeSetting`, `LightColorTheme`, `DarkColorTheme`, `EInkColors`, `DayEInkColors`, `NightEInkColors`, `resolveEInkColors`, `LocalEInkColors`, `EInkTypographySpec`, `LocalEInkTypography`, `buildEInkTypography`, `EInkTypography`, `rememberIsNightMode`, `EInkBootstrapSplash`, `EInkTheme`).
  - `ui/font/`: `EInkFontModels.kt` (`EInkFontCategory`, `EInkFontWeight`, `EInkFontSelection`, `EInkFontSource`, `EInkFontFamily`, `formatFontSelectionSummary`), `EInkFontTypefaceResolver.kt` (`ResolvedFontSlot`, `rememberResolvedComposeFontFamily`, `prewarmComposeFontFamily`, `evictCustomComposeFontCache`), `EInkFontCatalog.kt` (`20` bundled fonts; `opsz=15`), `OpenTypeTableSniffer.kt`, `CustomFontStore.kt` (`CustomFontTreeSource`).
  - `ui/components/`: `EInkPrimitives.kt`, `EInkTextField.kt`, `EInkPagination.kt`, `EInkScrollable.kt`, `EInkIcons.kt`, `EInkSwitch.kt` (`EInkSwitch*`, `computeEInkSwitchMetrics`), `EInkDropdown.kt` (`computeSettingControlWidthDp`, `EInkSelectButton`, `EInkSettingRow`, `EInkDropdownSettingRow`, `EInkPickerBody`, `EInkPickerHost`, `EInkAnchoredDropdownMenu`), `EInkFontPicker.kt` (`rememberCustomFontFolderLauncher`, `formatCustomFontFolderSubtitle`, `computeFontPickerRowsPerPage`, `EInkUiFontPickerScreen`, `EInkCompactFontPickerSheet`), `KompaktPreview.kt`, `EInkSettingsScaffold.kt` (`formatAutoDownloadOptionLabel`, `computeVisibleNonEInkThemeRows`, `EInkSettingsScaffold`), `EInkDevSettingsScreen.kt` (`formatPerformanceSummary`, `EInkDevSettingsScreen`).
- `res/font/`: 51 `.ttf` assets across 20 bundled families (`9` Serif, `8` Sans incl. `system_sans`, `3` Mono).
- `test/kotlin/`: `android/net/TestTreeUri`, `com/epod/eink/`: `artwork/MonochromeArtworkAndHeaderSnifferTest`, `preview/KompaktPreviewSpecTest`, `security/EncryptedSharedPreferencesFactoryTest`, `storage/SafeKeyAndBoundedMemoryCacheTest`, `system/LauncherIconManagerTest`, `system/PerformanceAndNetworkTest`, `ui/components/EInkDropdownTest`, `ui/components/EInkFontPickerTest`, `ui/components/EInkPaginationTest`, `ui/components/EInkScrollableTest`, `ui/components/EInkSettingsScaffoldTest`, `ui/font/CustomFontStoreTest`, `ui/font/OpenTypeTableSnifferAndCatalogTest`, `ui/theme/NightModeSettingTest`.

## Shared Library Invariants
- **No Material / AppCompat**: `androidx.compose.foundation` only (`BasicText`, `Box`, `Row`, `Column`, `Canvas`), `#FFFFFF`/`#000000` palette (or opt-in `LightColorTheme`/`DarkColorTheme` via `resolveEInkColors`), `LocalOverscrollConfiguration provides null`, `eInkClickable` (`indication = null`).
- **Auto Night Mode & Non E-Ink Themes (`NightModeSetting`, `EInkTheme`)**: Persist `NightModeSetting` (`AUTO`/`OFF`/`ON`, migrates `night_mode`) & `LightColorTheme`/`DarkColorTheme`. `EInkTheme` resolves UI font async via `rememberResolvedComposeFontFamily` (`EInkFontWeight.REGULAR`); never read `EInkTypography` in non-`@Composable` lambdas.
- **Typography & Custom Fonts (`EInkFontModels`, `EInkFontTypefaceResolver`, `OpenTypeTableSniffer`, `CustomFontStore`)**: Shared `ResolvedFontSlot` builds & 48-entry-LRU caches `PlatformFontFamily`/`Typeface.CustomFallbackBuilder` (API 29+) w/ `Font` fallback (precomputed `CustomFiles.fileStamp` avoids Main `stat()`). `OpenTypeTableSniffer` caps names `<=128` chars w/ linear camelCase splitter. `CustomFontStore` validates `isTreeUri`, checks `visitedDocIds` (`<=128`), `<=2048` entries, 12B SFNT header, `<=32 MB`/file, `<=256 MB` total, and persists metadata/releases old URI only after scan succeeds (throwing on root query failure).
- **Settings, Anchored Dropdowns & Font Pickers**: `EInkPickerHost` (`2.dp` halo, `BackHandler`, zero `Popup`); single-title TopBars; `EInkSettingRow`s (`104..120.dp`), two `1.dp` `EInkDivider`s, text-only themes, `"Wi-Fi"`/`"Any"`, 6-style `APP ICON` grid when `nonEInkMode`, `Dev Settings` last.
- **Artwork, Launcher Icons & Auth**: `MonochromeArtworkCache` (`.v2.png`/`.color.png`, `RGB_565`, `4 MB` LRU, `Mutex`, `16 MB` cap). `LauncherIconManager` (`install`, stop-deferred `scheduleApply` & `reconcileOnStartup`) swaps 6 aliases (`@DoNotInline` API 33+, enable-first API 28–32). `EncryptedSharedPreferencesFactory` uses `EphemeralMemorySharedPreferences` fallback—never plaintext.
- **Verify**:
  ```bash
  cd core-eink && JAVA_HOME=/tmp/android-toolchain/jdk17 ANDROID_HOME=/tmp/android-toolchain/android-sdk PATH="/tmp/android-toolchain/jdk17/bin:$PATH" ./gradlew testDebugUnitTest lintDebug
  ```
