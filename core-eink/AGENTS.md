# Core E-Ink (`:core-eink`, namespace `com.epod.eink`) Agent Instructions

Shared Android library (`include(":core-eink")` in `reader/` & `podcasts/`, standalone `core-eink/gradlew`) shared with future `music/`.

## Module Map (`core-eink/src/`)
- `main/kotlin/com/epod/eink/`:
  - `artwork/`: `ImageHeaderSniffer.kt`, `MonochromeLuminanceConverter.kt`, `MonochromeArtworkCache.kt`.
  - `preview/`: `KompaktPreviewSpec.kt` (`KompaktPreviewMode`, `KompaktViewportSpec`, `computeKompaktViewport`).
  - `security/`: `EncryptedSharedPreferencesFactory.kt` (Keystore recovery + `EphemeralMemorySharedPreferences`).
  - `storage/`: `BoundedMemoryCache.kt`, `SafeKey.kt`.
  - `system/`: `LauncherIconManager.kt`, `NetworkMonitor.kt`, `PerformanceDiagnostics.kt` (`ColdStartTracker`).
  - `ui/theme/`: `EInkTheme.kt` (`NightModeSetting`, `LightColorTheme`, `DarkColorTheme`, `EInkColors`, `EInkTypographySpec`, `LocalEInkTypography`, `buildEInkTypography`, `EInkTypography`, `EInkTheme`).
  - `ui/font/`: `EInkFontModels.kt` (`EInkFontCategory`, `EInkFontWeight`, `EInkFontSelection`, `EInkFontSource`, `EInkFontFamily`), `EInkFontCatalog.kt` (`20` bundled fonts), `OpenTypeTableSniffer.kt`, `CustomFontStore.kt`.
  - `ui/components/`: `EInkPrimitives.kt` (`eInkClickable`, swipes, `EInkButton`, `EInkIconButton`, `EInkBackButton`, `EInkTopBar`, `EInkCollapseTopBar`, `EInkSegmentedToggle`, `EInkPagerBar`, `EInkSeekBar`, `InstantPageFlipContainer`, `EInkPagedContainer`), `EInkTextField.kt`, `EInkPagination.kt` (`paginateItemsByHeight`), `EInkScrollable.kt`, `EInkIcons.kt`, `EInkDropdown.kt` (`EInkSwitch*`, `EInkDropdownSettingRow`, `EInkPicker*`, `EInkBottomSheetPicker`), `EInkFontPicker.kt` (`EInkUiFontPickerScreen`, `EInkCompactFontPickerSheet`, `[Reg|Med]` toggle, user/bundled divider), `KompaktPreview.kt`, `EInkSettingsScaffold.kt` (`EInkSettingsScaffold`, `EInkDevSettingsScreen`).
- `res/font/`: 51 `.ttf` assets across 20 bundled families (`9` Serif, `8` Sans incl. `system_sans`, `3` Mono).
- `test/kotlin/com/epod/eink/`: `artwork/MonochromeArtworkAndHeaderSnifferTest.kt`, `preview/KompaktPreviewSpecTest.kt`, `security/EncryptedSharedPreferencesFactoryTest.kt`, `storage/SafeKeyAndBoundedMemoryCacheTest.kt`, `system/LauncherIconManagerTest.kt`, `system/PerformanceAndNetworkTest.kt`, `ui/components/EInkDropdownTest.kt`, `ui/components/EInkFontPickerTest.kt`, `ui/components/EInkPaginationTest.kt`, `ui/components/EInkScrollableTest.kt`, `ui/components/EInkSettingsScaffoldTest.kt`, `ui/font/OpenTypeTableSnifferAndCatalogTest.kt`, `ui/theme/NightModeSettingTest.kt`.

## Shared Library Invariants
- **Zero Material / AppCompat**: Build UI strictly on `androidx.compose.foundation` (`BasicText`, `Box`, `Row`, `Column`, `Canvas`), strict `#FFFFFF`/`#000000` (or opt-in Non E-Ink themes), `LocalOverscrollConfiguration provides null`, and `eInkClickable` (`indication = null`).
- **Auto Night Mode & Themes (`NightModeSetting`, `EInkTheme`)**: Persist `NightModeSetting` (`AUTO`/`OFF`/`ON`, migrates `night_mode`) and `LightColorTheme`/`DarkColorTheme` via `readFromPrefs`/`writeToPrefs`. Pass `uiFontSelection`/`userFonts` to `EInkTheme`; never read `EInkTypography` inside non-`@Composable` lambdas.
- **Typography & Custom Fonts (`EInkFontCatalog`, `OpenTypeTableSniffer`, `CustomFontStore`)**: `OpenTypeTableSniffer` parses `name`/`OS/2`/`post`/`head`/`fvar` (`MONO`/`SERIF`/`SANS`, `supportsMedium` via `'wght'` 500 or static 500, no fake-bolding). `CustomFontStore` scans SAF trees (`depth <= 3`, `<= 256` files, `<= 32 MB`) into `filesDir/custom_fonts` + `manifest.tsv` for `warmFromCache()`.
- **Settings (`EInkSettingsScaffold`, `EInkDropdown`, `EInkFontPicker`)**: Wraps in `EInkPickerHost` (`BackHandler`, never `Popup`), left-aligned `EInkBackButton` headers, two `1.dp` `EInkDivider`s separating Appearance (incl. optional `UI FONT` & `FONT FOLDER` actions) / Sync+App / Account+Dev (`Dev Settings` last). Gate swatches & 6-style `APP ICON` grid on `nonEInkMode == true`. `EInkUiFontPickerScreen` & `EInkCompactFontPickerSheet` share `Serif | Sans | Mono` tabs, inline `[Reg | Med]` weight toggle, `tnum` samples, and `1.dp` user/bundled divider.
- **Artwork & Icons (`MonochromeArtworkCache`, `LauncherIconManager`)**: `.v2.png`/`.color.png` (`RGB_565`), `4 MB` LRU, `Mutex`, `16 MB` cap, orphan pruning. `LauncherIconManager` switches 6 `<activity-alias>` components (`setComponentEnabledSettings` API 33+, enable-before-disable API 28–32).
- **Auth Safety**: `EncryptedSharedPreferencesFactory` falls back to `EphemeralMemorySharedPreferences`—never plaintext prefs.
- **Verification**: `cd core-eink && JAVA_HOME=/tmp/android-toolchain/jdk17 ANDROID_HOME=/tmp/android-toolchain/android-sdk PATH="/tmp/android-toolchain/jdk17/bin:$PATH" ./gradlew testDebugUnitTest lintDebug`
