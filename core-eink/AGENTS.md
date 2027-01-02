# Core E-Ink (`:core-eink`, `com.epod.eink`)

Shared composite Android library included by `reader/`, `podcasts/`, and `camera/` (also standalone via `./scripts/verify.sh core-eink`).

## Map (`core-eink/src/main/kotlin/com/epod/eink/`)
- `artwork/`: Header sniffing, Rec. 601 + smoothstep S-curve luminance transcoding, region decoding, and `.v2.png`/`.color.png` disk+LRU cache (`ImageHeaderSniffer`, `MonochromeLuminanceConverter`, `MonochromeArtworkCache`).
- `preview/`: Kompakt `480×800` viewport sizing specs (`KompaktPreviewSpec`, `computeKompaktViewport`).
- `security/`: Keystore-backed encrypted prefs with recovery and in-memory fallback (`EncryptedSharedPreferencesFactory`, `EphemeralMemorySharedPreferences`).
- `storage/`: Safe filename hashing/atomic writes, LRU cache, and persisted appearance prefs (`SafeKey`, `BoundedMemoryCache`, `EInkAppearancePreferences`).
- `system/`: Base `EInkApplication`, bootstrap prewarm, deferred launcher icon aliases, Mudita display-mode IPC, network state, cutout probing, and startup diagnostics (`LauncherIconManager`, `MuditaDisplayModeController`, `NetworkMonitor`, `DisplayCutoutDetector`).
- `ui/theme/`: Strict E-Ink vs Tonal theme tokens, typography builder, and bootstrap splash (`EInkTheme`, `StrictEInkStyle`, `TonalNonEInkStyle`).
- `ui/font/`: 14 bundled + user SAF custom fonts, OpenType `wght`/`wdth` sniffer, Compose typeface cache, slot/axis resolver, and Android platform `Typeface` selector (`EInkFontCatalog`, `EInkFontTypefaceResolver`, `EInkFontSlotResolver`, `EInkAndroidTypefaceResolver`, `OpenTypeTableSniffer`, `CustomFontStore`).
- `ui/components/` (flat `package com.epod.eink.ui.components`):
  - `ui/components/chrome/`: Shared root shell frame, bars, buttons, Canvas glyphs, bottom tab bar, collapsible chrome, responsive padding, cutout overlay, and Kompakt preview container (`EInkAppShellFrame`, `EInkChromeAndButtons`, `EInkSystemBindings`, `EInkIcons`, `KompaktPreview`).
  - `ui/components/input/`: Click/gesture modifiers, static-cursor text field, seek bar, switches, inline/swipe action rows (`EInkGesturesAndModifiers`, `EInkTextField`, `EInkInlineActionRow`, `EInkSwipeActionRow`).
  - `ui/components/paging/`: Height-measured paged lists and E-Ink/Tonal scrollable wrappers (`EInkPagedContainer`, `InstantPageFlipContainer`, `EInkScrollable`).
  - `ui/components/navigation/`: Route-active push stack and animated overlays/toasts (`EInkPushNavigationHost`, `LocalEInkRouteActive`, `EInkAnimatedOverlay`).
  - `ui/components/settings/`: Shared settings/appearance/font-picker/dev-settings screens, grouped font list, axis controls, and route host (`EInkSettingsScaffold`, `EInkSettingsRoutes`, `EInkUiFontPickerScreen`, `EInkCompactFontPickerSheet`, `EInkFontPickerList`, `EInkFontPickerAxisControls`, `EInkDevSettingsScreen`).
- `res/font/`: 28 `.ttf` font assets across 14 families.
- `test-sqlite/`, `test-shared/`, `test/`: JDBC SQLite helper, shared Compose/bitmap/network test fixtures, unit tests, and Roborazzi matrix (`CoreEInkScreenshotTest`).

## Invariants
- **No Material/AppCompat**: Foundation-only UI. Strict E-Ink (`nonEInkMode = false`) uses pure B&W `DayEInkColors`/`NightEInkColors` and `StrictEInkStyle` (0 animations, 0 ripples, 0 overscroll, static cursor). Tonal (`nonEInkMode = true`) uses `LightColorTheme`/`DarkColorTheme`, `TonalNonEInkStyle` (1 dp border, 6 dp overlay shadow, `TonalPressIndication`, blink, overscroll, `ANIMATOR_DURATION_SCALE > 0` checked on `ON_RESUME`).
- **Fonts & Scales**: `EInkTheme` applies UI font, `widthPercent`, and `EInkUiFontScale` (85–140% via `LocalDensity.fontScale`). 48-slot Compose font cache; `USER`/`SERIF`/`SANS` sections stay orphan-header safe. `OpenTypeTableSniffer` caps <= 128 tables; `CustomFontStore` enforces `isTreeUri`, <= 128 dirs, <= 2048 files, 12 B SFNT header, <= 32 MB/file, <= 256 MB total.
- **Navigation & Overlays**: `EInkPushNavigationHost` renders 0 background routes in E-Ink, starts Frame-1 settled, and checks `!change.isConsumed` on swipe-back. All sheets/modals/overlays gate `BackHandler` on `LocalEInkRouteActive.current`. `EInkSettingsScaffold` enforces 600 dp max width, owns the two `1.dp` dividers, and pins `Dev Settings` last.
- **Artwork, Icons, Auth & Display**: `MonochromeArtworkCache` uses `.v2.png`/`.color.png` (`previewSuffixTag = "sm"`, `RGB_565`, 4 MB LRU, 16 MB cap); `MonochromeLuminanceConverter` caps full decodes at `2048 px` (`decodeRegionRgb565` for tall strips). `LauncherIconManager` uses 8 aliases with `DONT_KILL_APP` on API 33+. `EncryptedSharedPreferencesFactory` falls back to `EphemeralMemorySharedPreferences` (never plaintext). `MuditaDisplayModeController` sends `IMeinkService` tx `5` (`CLEAR` 3 / `QUALITY` 4; IME -> `CONTRAST` 1) off Main and cancels on pause/focus-loss/screen-off.
- **Verify**: `./scripts/verify.sh core-eink` (`--screenshots`, `--record`, `--tests`).
