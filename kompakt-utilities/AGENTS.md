# kompakt-utilities (`com.epod.utilities`) Agent Instructions

## Architecture & Build
- Pure Android framework Java app (zero Gradle/third-party deps, ~29 KB APK) targeting `minSdk = 28`, **`targetSdk = 28`** (required so `WifiManager.setWifiEnabled()` works on Android 12 without root or Shizuku).
- Build: `./kompakt-utilities/scripts/build.sh [--version-code <N>] [--version-name <vN>]` (`aapt2` -> `javac -source 11 -target 11` -> `d8` -> `zipalign` -> `apksigner`; prefers `build-tools/35.*` to avoid `34.0.0` `d8` NPE on JDK 21).
- Deploy: `./kompakt-utilities/scripts/adb-deploy.sh [ip:port]` (installs APK, grants `WRITE_SETTINGS` via `appops`, enables `UtilitiesAccessibilityService`, launches `MainActivity`).
- Release: `./kompakt-utilities/scripts/publish-release.sh [version]` (triggers `.github/workflows/release-kompakt-utilities.yml`, tag `kompakt-utilities-vN`, asset `epod-kompakt-utilities-vN.apk`).

## Source Map (`kompakt-utilities/src/com/epod/utilities/` unless noted)
- `kompakt-utilities/AndroidManifest.xml`: `com.epod.utilities`, `targetSdkVersion="28"`, `WRITE_SETTINGS`, `CHANGE_WIFI_STATE`, `ACCESS_NETWORK_STATE`, `ACCESS_FINE_LOCATION`, `INTERNET`, `WAKE_LOCK`, `READ/WRITE_EXTERNAL_STORAGE`, `FOREGROUND_SERVICE`, `RECEIVE_BOOT_COMPLETED`, `BIND_ACCESSIBILITY_SERVICE`.
- `MainActivity.java`: Stage 1 non-scrolling 2×2 tile grid (`SquareTileLayout` with glyph, title, `ON`/`OFF`), live status header, permission banners, active File Transfer tile inversion.
- `UiKit.java`: Monochrome E-Ink UI helpers (`dp`, `makeBorderBox`, `makeButton`, `makeSectionHeader`, `makeTopBar`, `btnParams`, `styleToggle`, `formatSleepDelay`, `formatWifiDelay`, permission buttons).
- `QuickBrightnessActivity.java`: Stage 2 **Quick Brightness** (`ON/OFF` toggle + perceptual `1–255` **Off / Low / Medium / High** monochrome sliders using `BrightnessScale` saving to `Prefs` without live-applying).
- `BrightnessScale.java`: Pure Java 11 (zero Android imports) Weber-Fechner logarithmic mapping (`progressToBrightness`, `brightnessToProgress`).
- `ScreenSleepActivity.java`: Stage 2 **Screen Sleep** (`ON/OFF` toggle + `60s / 2m / 5m / 10m` delay cycle, permission prompts).
- `WifiSleepActivity.java`: Stage 2 **Wi-Fi Sleep** (`ACTIVE/PAUSED` toggle, `Immediate / 15s / 30s / 60s` delay cycle, charging guard, last event footer).
- `FileTransferActivity.java`: Stage 2 E-Ink UI for Local Wi-Fi / Direct Hotspot (`168dp` `QrEncoder` QR view with 4-module quiet zone, running-panel tabs `1. Wi-Fi` / `2. URL` / `Text` for Hotspot and `QR Code` / `Text Drop` for Local Wi-Fi, PIN modes, idle auto-stop, Text Drop copy/share, permission prompts).
- `FileTransferService.java`: `IMPORTANCE_LOW` foreground service (`NOTIF_ID = 1002`) hosting `FileTransferServer` (`8080..8089`), `MediaThumbnailProvider`, `LocalOnlyHotspot` + AP IPv4 discovery, `WIFI_MODE_FULL_HIGH_PERF` `WifiLock`, idle auto-stop, clipboard/text-drop sync.
- `MediaThumbnailProvider.java`: Android API 28+ `FileTransferServer.ThumbnailProvider` using `ImageDecoder` + `MediaMetadataRetriever` with `4 MB` `LruCache` (evicted on teardown) and `Semaphore(2)` decode cap.
- `FileTransferServer.java`, `QrEncoder.java`: Pure Java 11 HTTP/1.1 file/text-drop server (canonical guard, optional 4-digit PIN + rate limit, Range & `?inline=1` media preview, `GET /api/thumb` with ETag/304, chunked `POST /api/download-zip`, atomic uploads; list-only SPA with `36×36` lazy thumbnails, `#previewModal` image/video/audio lightbox, Clipboard/Upload/Refresh SVG icons, single-row multi-select bar, header sort, `#/path` history) and QR encoder (v1..10, ECC M).
- `kompakt-utilities/test/com/epod/utilities/FileTransferCoreTest.java`, `BrightnessScaleTest.java`: Pure-JVM unit tests for `FileTransferServer`, `QrEncoder`, and `BrightnessScale`.
- `UtilitiesAccessibilityService.java`: Long-press `KEYCODE_BACK` (350 ms, gated on `Prefs.isQuickBrightnessEnabled`) **Off / Low / Medium / High** `TYPE_ACCESSIBILITY_OVERLAY` bottom sheet; short-press Back via `GLOBAL_ACTION_BACK`; 1×1 `FLAG_WATCH_OUTSIDE_TOUCH` watcher + **Screen Sleep** (`Prefs.getScreenSleepDelaySec`, default `60s`), dims to **Off** if `cur > offVal`, shows full-screen touch shield + `ic_lock` **"Tap to dismiss"** popup, swallowing first input to restore brightness.
- `kompakt-utilities/res/drawable/`: Pure `#000000` 24×24dp vector icons (`ic_file_transfer.xml`, `ic_brightness.xml`, `ic_screen_sleep.xml`, `ic_wifi_sleep.xml`, `ic_lock.xml`).
- `WifiSleepService.java`: Silent `IMPORTANCE_MIN` foreground service listening for `ACTION_SCREEN_OFF`/`ACTION_SCREEN_ON`, scheduling `AlarmManager.setExactAndAllowWhileIdle`, skipping disable while `FileTransferService.isRunning()`, respecting manual Wi-Fi off and charging.
- `BrightnessHelper.java`: `Settings.System.SCREEN_BRIGHTNESS` (`1..255`, where `1` = `mActualBacklight 0.0` on MuditaOS K; `0` is ignored by Android 12).
- `Prefs.java`, `BootReceiver.java`, `DisableWifiReceiver.java`: SharedPreferences persistence (`bright_med` default `8`), boot auto-start, alarm receiver.

## Non-Negotiable Invariants
- Keep `targetSdkVersion="28"` in `AndroidManifest.xml`—bumping to `29+` breaks `WifiManager.setWifiEnabled()` and legacy shared-storage access for File Transfer.
- Keep `canRetrieveWindowContent="false"` in `accessibility_service_config.xml`.
- Always remove the wake shield on `ACTION_SCREEN_OFF`, popup open, timeout disable, and service destroy so touches can never be left blocked.
- Do not dismiss the brightness bottom sheet on the `ACTION_UP` of the same long-press Back that opened it (`backLongPressed` guard).
- Keep `FileTransferServer.java`, `QrEncoder.java`, and `BrightnessScale.java` pure Java 11 (zero Android imports) so JVM unit tests compile and run directly without Android SDK stubs.
- `WifiSleepService.disableWifiNow()` must keep Wi-Fi on while `FileTransferService.isRunning()` is true.
