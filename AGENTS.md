# epod-apps Agent Instructions

## Toolchain & Fast Verification
- `java` is **not** on default `$PATH` in local CLI sessions, and fresh git worktrees lack gitignored `local.properties` (`sdk.dir=/tmp/android-toolchain/android-sdk`). Always pass `JAVA_HOME`, `ANDROID_HOME`, and `PATH`:
  ```bash
  cd core-eink && JAVA_HOME=/tmp/android-toolchain/jdk17 ANDROID_HOME=/tmp/android-toolchain/android-sdk PATH="/tmp/android-toolchain/jdk17/bin:$PATH" ./gradlew testDebugUnitTest lintDebug
  cd reader && JAVA_HOME=/tmp/android-toolchain/jdk17 ANDROID_HOME=/tmp/android-toolchain/android-sdk PATH="/tmp/android-toolchain/jdk17/bin:$PATH" ./gradlew testDebugUnitTest lintDebug
  cd podcasts && JAVA_HOME=/tmp/android-toolchain/jdk17 ANDROID_HOME=/tmp/android-toolchain/android-sdk PATH="/tmp/android-toolchain/jdk17/bin:$PATH" ./gradlew testDebugUnitTest lintDebug
  ```
- Stack: Gradle 8.9, AGP 8.5.2, Kotlin 2.0.21 (KSP, Compose compiler plugin), Java 17 bytecode, `compileSdk 34`, `minSdk 28`, `targetSdk 34`.
- Shared library `core-eink/` (`include(":core-eink")` / `project(":core-eink")` in app builds + standalone `core-eink/gradlew`, namespace `com.epod.eink`) hosts shared security, storage, monochrome luminance/sniffing, preview, system, theme, primitives, icons, and Settings/Dev Settings scaffolds.

## Target Hardware & Layout Constraints
- **Mudita Kompakt**: 4.3" Carta 1300 E-Ink (`480 × 800 px`, `240 dpi` / `1.5x` density = `320 × 533 dp`, MuditaOS K / API 31, **zero Google Mobile Services**).
- Every screen must fit `320 × 533 dp` cleanly without clipping or relying on free-scrolling overflow. Verify layout changes with `KompaktPreviewContainer` (`KompaktPreview.kt`).

## Non-Negotiable E-Ink UI & Compose Invariants
- **No Material / AppCompat**: Zero `androidx.compose.material*` or `AppCompat` dependencies. Build strictly on `androidx.compose.foundation` (`BasicText`, `Box`, `Row`, `Column`, `Canvas`) + `EInkPrimitives.kt`.
- **Strict 2-Token Palette**: Use `EInkTheme.colors` (`DayEInkColors` `#FFFFFF`/`#000000`, `NightEInkColors` `#000000`/`#FFFFFF`). Never add gray fills, gray borders, gradients, or elevation shadows.
- **Zero Motion & Ripples**: Always use `eInkClickable` (`indication = null`), preserve `LocalOverscrollConfiguration provides null` in `EInkTheme`, and forbid animations, transitions, and shimmers.
- **Static Text Cursors**: Suppress Compose's 2 Hz cursor blink coroutine (`cursorBrush = SolidColor(Color.Unspecified)`) and draw a manual static cursor in `drawWithContent` when focused.
- **Paged Viewports, Icons & Settings**: Prefer fixed-cell paged screens (`InstantPageFlipContainer`) over free-scrolling lists. Draw all icons via `Canvas` in `EInkIcons.kt` / app-specific icon files (never emoji/font glyphs). Apply `fontFeatureSettings = "tnum"` on dynamic counters and timestamps. In `EInkSettingsScaffold` and `*SettingsScreen*.kt`, use **zero** horizontal `EInkDivider`s and always pin `Dev Settings` last.
- **Monochrome Artwork (`MonochromeArtworkRepository` + `SafeKey`)**:
  - Composite alpha over white, convert via Rec. 601 luma + smoothstep S-curve LUT (`sCurveLut`), cache `.v2.png` files using `SafeKey` (strict regex / SHA-256 + canonical path traversal guard), and decode as `Bitmap.Config.RGB_565` (`4 MB` RAM LRU).
  - **Never** photo-invert book covers, inline images, or podcast artwork in Night Mode.

## Runtime, Battery & Security Invariants
- **0 Hz Screen-Off Discipline**: Gate all UI tickers and foreground polling loops on `Lifecycle.State.RESUMED` + `PowerManager.isInteractive` (`0 Hz` when paused or screen-off).
- **Cold Start**: Keep `Application.onCreate()` non-blocking (`AppContainer.prewarmAsync()` on `Dispatchers.IO`) and preserve `reportFullyDrawn()` after first frame in `MainActivity`.
- **Auth Token Safety**: `AuthStore` uses `EncryptedSharedPreferences` with Keystore corruption recovery (`delete` + recreate) and `EphemeralMemorySharedPreferences` fallback—**never** fall back to plaintext disk prefs.
- **Unified Signing**: Both `debug` and `release` builds use the shared `epod` signing config (`keystore.properties` or `EPOD_KEYSTORE_*`) so local `adb` builds and Obtainium releases upgrade seamlessly.
- **Launcher Icon Switching (`LauncherIconManager`)**: Toggles `.LauncherIconLight` / `.LauncherIconDark` `<activity-alias>` components with `DONT_KILL_APP`, using atomic `PackageManager.setComponentEnabledSettings` on API 33+ and enable-before-disable sequential calls on API 28–32 so the package never transiently lacks a `LAUNCHER` activity.

## Unit-Test Patterns
- Constructor-inject `CoroutineDispatcher`, clock lambdas (`nowMs`/`clockMs`), and `OkHttpClient`/`Call.Factory`. Never call `runBlocking` inside a single-threaded `StandardTestDispatcher` test (use a manually queued `CoroutineDispatcher` gate); `Test` tasks enforce a 2-minute timeout, and headless `--no-daemon` runs should pass `-Dkotlin.compiler.execution.strategy=in-process`.
- JVM unit tests have `isReturnDefaultValues = true` (`BitmapFactory` returns `null`); test image paths via `ImageHeaderSniffer` or injected bitmap/transcoder fakes.

## Progressive Context Pointers
- Shared library & app invariants: [`core-eink/AGENTS.md`](./core-eink/AGENTS.md), [`reader/AGENTS.md`](./reader/AGENTS.md), [`podcasts/AGENTS.md`](./podcasts/AGENTS.md), [`music/AGENTS.md`](./music/AGENTS.md).
- Device deploy, `perf-check`, and Obtainium release runbooks: [`.agents/skills/epod-device-ops/SKILL.md`](./.agents/skills/epod-device-ops/SKILL.md).

## Documentation & Context Maintenance
- **Same-Commit Sync**: Update `<app>/AGENTS.md` on `.kt`/`.sh` add/rename/remove, invariant changes, or new footguns. Update `<app>/README.md` *only* for user-facing feature, control, Settings, or build/release changes.
- **Replace In Place & `< 6 KB` Cap**: Edit bullets in place—never append changelogs. Keep each `AGENTS.md` `< 6,000` bytes; run `./scripts/check-docs.sh` before committing.
