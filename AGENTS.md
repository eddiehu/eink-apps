# eink-apps Agent Instructions

## Toolchain & Fast Verification
- **`scripts/verify.sh`**: Sets `JAVA_HOME`/`ANDROID_HOME`/`PATH`, splits unit/lint from Roborazzi (`isRoborazziRun`), stops daemons on `all`:
  ```bash
  ./scripts/verify.sh core-eink                     # --unit --lint
  ./scripts/verify.sh reader --unit --lint --screenshots
  ./scripts/verify.sh podcasts --record --tests 'com.epod.podcasts.screenshot.*'
  ./scripts/verify.sh all                           # all modules + --stop-daemons
  ```
- **Scoped**: `core-eink` font/asset edits: `./scripts/verify.sh core-eink --unit --lint --screenshots --tests 'com.epod.eink.screenshot.CoreEInkScreenshotTest.uiFontPickerScreen_*'` + `--compile` on `reader`/`podcasts`.
- Stack: Gradle 8.9, AGP 8.5.2, Kotlin 2.0.21 (KSP/Compose), Java 17, `compileSdk 34`, `minSdk 28`, `targetSdk 34`. `:core-common` (`com.epod.common`): host-guard, transport-guard primitives, bounded-reader, HTML-entity, URL-redactor; `:core-eink` (`com.epod.eink`): security, storage, artwork, preview, system, theme, primitives, icons, Settings/Dev scaffolds.

## Target Hardware & Layout Constraints
- **Mudita Kompakt**: 4.3" E-Ink (`480×800 px`, `240 dpi`/`1.5x` = `320×533 dp`, MuditaOS K/API 31, **zero GMS**). Fit `320×533 dp` (no clip/free-scroll); verify via `KompaktPreviewContainer` (`KompaktPreview.kt`).

## Non-Negotiable UI & Compose Invariants
- **No Material/AppCompat**: Zero `androidx.compose.material*` or `AppCompat`. Use `androidx.compose.foundation` (`BasicText`, `Box`, `Row`, `Column`, `Canvas`) + `:core-eink` (`EInkChromeAndButtons.kt`, `EInkGesturesAndModifiers.kt`).
- **Two-Mode Theme (`EInkTheme`)**: Strict E-Ink (`nonEInkMode = false`) uses `DayEInkColors` `#FFFFFF`/`#000000` & `NightEInkColors` `#000000`/`#FFFFFF` (`StrictEInkStyle`: no gray, gradients, shadows, animations, ripples, overscroll). Tonal (`nonEInkMode = true`) uses `LightColorTheme`/`DarkColorTheme` & `TonalNonEInkStyle` (`core-eink/AGENTS.md`).
- **Static Cursors**: `cursorBrush = SolidColor(Color.Unspecified)` + manual static cursor in `drawWithContent` when focused.
- **Paged Viewports, Icons & Settings**: Prefer fixed-cell `InstantPageFlipContainer`. Icons via `Canvas` (`EInkIcons.kt`/app icons; no emoji/font glyphs). `fontFeatureSettings="tnum"` on counters/timestamps. Zero `EInkDivider`s in `*SettingsScreen*.kt`; `EInkSettingsScaffold` adds two `1.dp` dividers + pins `Dev Settings` last.
- **Artwork (`MonochromeArtworkCache` + `SafeKey`)**: `MonochromeArtworkRepository` delegates to `MonochromeArtworkCache` (alpha/white->Rec.601+`sCurveLut`, `.v2.png`/`.color.png` via `SafeKey`+traversal guard, `RGB_565`, `4 MB` LRU). **Never** photo-invert covers/inline/podcast art in Night Mode.
- **List Perf**: Keep `SubcomposeLayout`/`BoxWithConstraints` off closed rows (`Layout` + placement writes); `remember`-key list slices/actions.

## Runtime, Battery & Security Invariants
- **0 Hz Screen-Off**: Gate UI tickers/polling on `Lifecycle.State.RESUMED` + `PowerManager.isInteractive`.
- **Cold Start**: Non-blocking `Application.onCreate()` (`AppContainer.prewarmAsync()` on `Dispatchers.IO`); `reportFullyDrawn()` after Frame 1 in `MainActivity`.
- **Auth & Signing**: `EncryptedSharedPreferencesFactory` (`DefaultAccountStore`, `AuthStore`): `EncryptedSharedPreferences` + Keystore recovery + `EphemeralMemorySharedPreferences` (no plaintext fallback). `debug`/`release` share `epod` signing (`keystore.properties`/`EPOD_KEYSTORE_*`).
- **Launcher Icons (`LauncherIconManager`)**: `install(app)` in `Application.onCreate()`, stop-deferred `scheduleApply` (API 33+ `DONT_KILL_APP`/API 28–32 enable-first), `reconcileOnStartup`; `anydpi-v26` + 5-density PNGs for 8 aliases.
- **Mudita E-Ink Mode (`MuditaDisplayModeController`)**: Foreground E-Ink on Kompakt sets `IMeinkService` tx `5` (Settings `CLEAR` `3`, Reader `FormattingSheet` `QUALITY` `4`; IME->`CONTRAST` `1`; Dev Settings read-only) off Main; cancels pause/focus/screen-off.

## Unit-Test & Screenshot Patterns
- Inject `CoroutineDispatcher`, clocks (`nowMs`/`clockMs`), `OkHttpClient`/`Call.Factory`. Never `runBlocking` in single-threaded `StandardTestDispatcher` tests (use queued gate); `Test` timeout 2m (5m Roborazzi); headless `--no-daemon` needs `-Dkotlin.compiler.execution.strategy=in-process`.
- JVM unit tests set `isReturnDefaultValues = true` (`BitmapFactory`->`null`); test images via `ImageHeaderSniffer`/fakes.
- **Roborazzi & UI**: `com.epod.*.screenshot.*` targets `w320dp-h533dp-hdpi` (SDK 34), prewarms `prewarmComposeFontFamily`, runs `*roborazzi*` + Compose UI tests.
- **Necessary & Sufficient Testing Policy**:
  - Test each invariant once at its lowest owning layer (Engine/Repo/`core-eink`: mechanics; ViewModels: projection/epoch/wiring; Compose UI: screen callbacks/visibility).
  - Right-size Roborazzi (`core-eink`: full palette matrix; apps: `einkDay` + `140Scale_einkDay` default, `einkNight`/`nonEInkTonal` on 1–2 representative screens).
  - Avoid hardcoded-constant/prompt-prose mirror tests; keep test files modular (`< 1,500 LOC` soft cap) with `core-eink/test-shared` helpers + `@Rule TemporaryFolder`.

## Progressive Context & Docs
- Modules: [`core-eink/AGENTS.md`](./core-eink/AGENTS.md), [`reader/AGENTS.md`](./reader/AGENTS.md), [`podcasts/AGENTS.md`](./podcasts/AGENTS.md), [`camera/AGENTS.md`](./camera/AGENTS.md), [`kompakt-utilities/AGENTS.md`](./kompakt-utilities/AGENTS.md), [`adb-beam-helper/AGENTS.md`](./adb-beam-helper/AGENTS.md), [`music/AGENTS.md`](./music/AGENTS.md). Ops: [`.agents/skills/epod-device-ops/SKILL.md`](./.agents/skills/epod-device-ops/SKILL.md).
- Sync `<app>/AGENTS.md` on `.kt`/`.sh`/invariant changes (`<app>/README.md` only for user/build changes). Edit in place, keep `< 6,000` bytes; run `./scripts/check-docs.sh` pre-commit.
