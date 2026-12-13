# kompakt-utilities (`com.epod.utilities`) Agent Instructions

## Architecture & Build
- Pure Android framework Java app (zero Gradle/third-party deps, ~29 KB APK) targeting `minSdk = 28`, **`targetSdk = 28`** (required so `WifiManager.setWifiEnabled()` works on Android 12 without root or Shizuku).
- Build via `./kompakt-utilities/scripts/build.sh [--version-code <N>] [--version-name <vN>]` (`aapt2` -> `javac -source 11 -target 11` -> `d8` -> `zipalign` -> `apksigner`; prefers `build-tools/35.*` to avoid `34.0.0` `d8` NPE on JDK 21; substitutes version flags in `$BUILD/AndroidManifest.xml`).
- Deploy via `./kompakt-utilities/scripts/adb-deploy.sh [ip:port]`, which installs the APK, grants `WRITE_SETTINGS` via `appops`, appends `UtilitiesAccessibilityService` to `enabled_accessibility_services`, and launches `MainActivity`.
- Release via `./kompakt-utilities/scripts/publish-release.sh [version]` (triggers `.github/workflows/release-kompakt-utilities.yml`, tag `kompakt-utilities-vN`, asset `epod-kompakt-utilities-vN.apk`).

## Source Map
- `kompakt-utilities/AndroidManifest.xml`: `com.epod.utilities`, `targetSdkVersion="28"`, `WRITE_SETTINGS`, `CHANGE_WIFI_STATE`, `ACCESS_NETWORK_STATE`, `ACCESS_FINE_LOCATION`, `INTERNET`, `WAKE_LOCK`, `READ/WRITE_EXTERNAL_STORAGE`, `FOREGROUND_SERVICE`, `RECEIVE_BOOT_COMPLETED`, `BIND_ACCESSIBILITY_SERVICE`.
- `kompakt-utilities/src/com/epod/utilities/MainActivity.java`: Stage 1 non-scrolling 2×2 square-tile grid (`SquareTileLayout`, `ic_file_transfer`, `ic_brightness`, `ic_screen_sleep`, `ic_wifi_sleep` showing glyph, title, and `ON`/`OFF`), live status header, conditional permission banners, and active File Transfer tile inversion.
- `kompakt-utilities/src/com/epod/utilities/UiKit.java`: Package-private monochrome E-Ink UI helpers (`dp`, `makeBorderBox`, `makeButton`, `makeSectionHeader`, `makeTopBar`, `btnParams`, `styleToggle`, `formatSleepDelay`, `formatWifiDelay`, permission button helpers).
- `kompakt-utilities/src/com/epod/utilities/QuickBrightnessActivity.java`: Stage 2 **Quick Brightness** (`ON/OFF` toggle + `1–255` Off/Low/High inputs that save without live-applying, permission prompts).
- `kompakt-utilities/src/com/epod/utilities/ScreenSleepActivity.java`: Stage 2 **Screen Sleep** (`ON/OFF` toggle + `60s / 2m / 5m / 10m` delay cycle, permission prompts).
- `kompakt-utilities/src/com/epod/utilities/WifiSleepActivity.java`: Stage 2 **Wi-Fi Sleep** (`ACTIVE/PAUSED` toggle, `Immediate / 15s / 30s / 60s` delay cycle, charging guard, last event footer).
- `kompakt-utilities/src/com/epod/utilities/FileTransferActivity.java`: Stage 2 E-Ink UI for Local Wi-Fi / Direct Hotspot transfer (`QrEncoder` QR view with 4-module quiet zone, Hotspot `[1. Join Wi-Fi]` / `[2. Open URL]` toggle, PIN modes, idle auto-stop, Text Drop copy/share, inline storage & location prompts).
- `kompakt-utilities/src/com/epod/utilities/FileTransferService.java`: `IMPORTANCE_LOW` foreground service (`NOTIF_ID = 1002`) hosting `FileTransferServer` (`8080..8089`), `LocalOnlyHotspot` + AP IPv4 discovery, `WIFI_MODE_FULL_HIGH_PERF` `WifiLock`, idle auto-stop, and clipboard/text-drop sync.
- `kompakt-utilities/src/com/epod/utilities/FileTransferServer.java`, `QrEncoder.java`: Pure Java 11 HTTP/1.1 file/text-drop server (canonical guard, optional 4-digit PIN + rate limit, Range & chunked `POST /api/download-zip`, atomic uploads; SPA starts at `""`, top-bar Clipboard modal/Upload/Refresh SVG icons, in-place single-row multi-select toolbar, `#/path` history) and QR encoder (v1..10, ECC M).
- `kompakt-utilities/test/com/epod/utilities/FileTransferCoreTest.java`: Pure-JVM unit tests for `FileTransferServer` and `QrEncoder`.
- `kompakt-utilities/src/com/epod/utilities/UtilitiesAccessibilityService.java`: Long-press `KEYCODE_BACK` (350 ms, gated on `Prefs.isQuickBrightnessEnabled`) **Off / Low / High** `TYPE_ACCESSIBILITY_OVERLAY` bottom sheet; short-press Back via `GLOBAL_ACTION_BACK` (native pass-through when disabled); 1×1 `FLAG_WATCH_OUTSIDE_TOUCH` watcher + **Screen Sleep** (`Prefs.getScreenSleepDelaySec`, default `60s`) at any brightness, dims to **Off** if `cur > offVal`, shows full-screen touch shield + `ic_lock` **"Tap to dismiss"** popup, swallowing first input to restore brightness.
- `kompakt-utilities/res/drawable/`: Pure `#000000` 24×24dp vector icons (`ic_file_transfer.xml`, `ic_brightness.xml`, `ic_screen_sleep.xml`, `ic_wifi_sleep.xml`, `ic_lock.xml`).
- `kompakt-utilities/src/com/epod/utilities/WifiSleepService.java`: Silent `IMPORTANCE_MIN` foreground service listening for `ACTION_SCREEN_OFF`/`ACTION_SCREEN_ON`, scheduling a single `AlarmManager.setExactAndAllowWhileIdle` alarm, skipping disable while `FileTransferService.isRunning()`, respecting manual Wi-Fi off and charging.
- `kompakt-utilities/src/com/epod/utilities/BrightnessHelper.java`: `Settings.System.SCREEN_BRIGHTNESS` (`1..255`, where `1` = `mActualBacklight 0.0` on MuditaOS K; `0` is ignored by Android 12).
- `kompakt-utilities/src/com/epod/utilities/Prefs.java`, `BootReceiver.java`, `DisableWifiReceiver.java`: SharedPreferences persistence, boot auto-start, and alarm receiver.

## Non-Negotiable Invariants
- Keep `targetSdkVersion="28"` in `AndroidManifest.xml`—bumping to `29+` breaks `WifiManager.setWifiEnabled()` and legacy shared-storage access for File Transfer.
- Keep `canRetrieveWindowContent="false"` in `accessibility_service_config.xml`.
- Always remove the wake shield on `ACTION_SCREEN_OFF`, popup open, timeout disable, and service destroy so touches can never be left blocked.
- Do not dismiss the brightness bottom sheet on the `ACTION_UP` of the same long-press Back that opened it (`backLongPressed` guard).
- Keep `FileTransferServer.java` and `QrEncoder.java` pure Java 11 (zero Android imports) so `FileTransferCoreTest` compiles and runs directly on JVM.
- `WifiSleepService.disableWifiNow()` must keep Wi-Fi on while `FileTransferService.isRunning()` is true.
