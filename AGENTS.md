# epod-apps Agent Instructions

## Toolchain & Fast Verification
- **Fast Verification Wrapper (`scripts/verify.sh`)**: Exports `JAVA_HOME`/`ANDROID_HOME`/`PATH`, keeps unit/lint separate from Roborazzi (so `isRoborazziRun` never skips unit tests), and stops daemons between modules on `all` to prevent OOM:
  ```bash
  ./scripts/verify.sh core-eink                     # default: --unit --lint
  ./scripts/verify.sh reader --unit --lint --screenshots
  ./scripts/verify.sh podcasts --record --tests 'com.epod.podcasts.screenshot.*'
  ./scripts/verify.sh all                           # core-eink -> reader -> podcasts (auto --stop-daemons)
  ```
- **Scoped Verification**: For `core-eink` asset/font-only edits, run `./scripts/verify.sh core-eink --unit --lint --screenshots --tests 'com.epod.eink.screenshot.CoreEInkScreenshotTest.uiFontPickerScreen_*'` plus `--compile` on `reader` and `podcasts`.
- Stack: Gradle 8.9, AGP 8.5.2, Kotlin 2.0.21 (KSP, Compose), Java 17, `compileSdk 34`, `minSdk 28`, `targetSdk 34`. `core-common/` (`:core-common`, `com.epod.common`) hosts pure-JVM host-guard, bounded-reader, HTML-entity & URL-redactor utils; `core-eink/` (`:core-eink`, `com.epod.eink`) hosts security, storage, artwork, preview, system, theme, primitives, icons, Settings/Dev scaffolds.

## Target Hardware & Layout Constraints
- **Mudita Kompakt**: 4.3" Carta 1300 E-Ink (`480×800 px`, `240 dpi`/`1.5x` = `320×533 dp`, MuditaOS K/API 31, **zero GMS**). Fit `320×533 dp` without clipping or free-scroll overflow; verify via `KompaktPreviewContainer` (`KompaktPreview.kt`).

## Non-Negotiable UI & Compose Invariants
- **No Material/AppCompat**: Zero `androidx.compose.material*` or `AppCompat`. Use `androidx.compose.foundation` (`BasicText`, `Box`, `Row`, `Column`, `Canvas`) + `EInkPrimitives.kt`.
- **Two-Mode Theme (`EInkTheme`)**: Strict E-Ink (`nonEInkMode = false`) uses 2-token `DayEInkColors` `#FFFFFF`/`#000000` & `NightEInkColors` `#000000`/`#FFFFFF` (`StrictEInkStyle`: no gray fills/borders, gradients, shadows, animations, ripples, overscroll). Non-E-Ink Tonal (`nonEInkMode = true`) uses `LightColorTheme`/`DarkColorTheme` & `TonalNonEInkStyle` (see `core-eink/AGENTS.md`).
- **Static Cursors**: `cursorBrush = SolidColor(Color.Unspecified)` + manual static cursor in `drawWithContent` when focused.
- **Paged Viewports, Icons & Settings**: Prefer fixed-cell paged screens (`InstantPageFlipContainer`). Draw icons via `Canvas` (`EInkIcons.kt`/app icons; no emoji/font glyphs). `fontFeatureSettings="tnum"` on counters/timestamps. Zero `EInkDivider`s in `*SettingsScreen*.kt`; `EInkSettingsScaffold` adds two `1.dp` dividers + pins `Dev Settings` last.
- **Artwork (`MonochromeArtworkCache` + `SafeKey`)**: App `MonochromeArtworkRepository` delegates to `MonochromeArtworkCache` (alpha over white -> Rec. 601 luma + `sCurveLut`, `.v2.png`/`.color.png` via `SafeKey` regex/SHA-256 + traversal guard, `RGB_565`, `4 MB` LRU). **Never** photo-invert covers/inline/podcast art in Night Mode.
- **List Perf**: Keep `SubcomposeLayout`/`BoxWithConstraints` off closed rows (`Layout` + placement writes); `remember`-key list slices & row actions.

## Runtime, Battery & Security Invariants
- **0 Hz Screen-Off**: Gate UI tickers/polling on `Lifecycle.State.RESUMED` + `PowerManager.isInteractive`.
- **Cold Start**: Keep `Application.onCreate()` non-blocking (`AppContainer.prewarmAsync()` on `Dispatchers.IO`); keep `reportFullyDrawn()` after Frame 1 in `MainActivity`.
- **Auth Safety**: `EncryptedSharedPreferencesFactory` (backing Reader `DefaultAccountStore` and Podcasts `AuthStore`) uses `EncryptedSharedPreferences` + Keystore recovery (`delete`+recreate) + `EphemeralMemorySharedPreferences`—no plaintext disk fallback.
- **Unified Signing**: `debug`/`release` share `epod` signing (`keystore.properties`/`EPOD_KEYSTORE_*`) for seamless `adb`/Obtainium upgrades.
- **Launcher Icons (`LauncherIconManager`)**: `install(app)` in `Application.onCreate()`, stop-deferred `scheduleApply` (atomic `DONT_KILL_APP` API 33+ / enable-first API 28–32), `reconcileOnStartup`; `anydpi-v26` + 5-density PNGs for all 8 aliases.
- **Mudita E-Ink Mode (`MuditaDisplayModeController`)**: On Mudita Kompakt in foreground E-Ink mode, sets `IMeinkService` tx `5` (Settings `CLEAR` `3`, Reader `FormattingSheet` per-tab `QUALITY` `4`; IME->`CONTRAST` `1`; Dev Settings read-only) off Main; cancels pause/focus/screen-off.

## Unit-Test & Screenshot Patterns
- Inject `CoroutineDispatcher`, clocks (`nowMs`/`clockMs`), `OkHttpClient`/`Call.Factory`. Never `runBlocking` in single-threaded `StandardTestDispatcher` tests (use queued gate); `Test` timeout 2m (5m Roborazzi); headless `--no-daemon` needs `-Dkotlin.compiler.execution.strategy=in-process`.
- JVM unit tests set `isReturnDefaultValues = true` (`BitmapFactory`->`null`); test images via `ImageHeaderSniffer` or fakes.
- **JVM Screenshots & UI Matrix (Roborazzi + Robolectric)**: `com.epod.*.screenshot.*` targets `w320dp-h533dp-hdpi` (SDK 34), prewarms via `prewarmComposeFontFamily`, runs separately (`*roborazzi*`). Cover E-Ink Day/Night, Non-E-Ink Tonal & `140%` font scale on new/reworked screens, plus Compose UI tests for stateful flows (tabs, strips, dismissals, toasts).

## Progressive Context Pointers
- Module invariants: [`core-eink/AGENTS.md`](./core-eink/AGENTS.md), [`reader/AGENTS.md`](./reader/AGENTS.md), [`podcasts/AGENTS.md`](./podcasts/AGENTS.md), [`utilities/AGENTS.md`](./utilities/AGENTS.md), [`music/AGENTS.md`](./music/AGENTS.md).
- Device ops & releases: [`.agents/skills/epod-device-ops/SKILL.md`](./.agents/skills/epod-device-ops/SKILL.md).

## Documentation & Context Maintenance
- **Same-Commit Sync**: Update `<app>/AGENTS.md` on `.kt`/`.sh` add/rename/remove, invariant changes, or footguns; `<app>/README.md` only for user-facing/build changes.
- **Replace In Place & `< 6 KB` Cap**: Edit in place (no changelogs), keep each `AGENTS.md` `< 6,000` bytes; run `./scripts/check-docs.sh` pre-commit.
