# utilities (`com.epod.utilities`) Agent Instructions

## Architecture & Build
- Pure Android framework Java app (zero Gradle/third-party deps, ~29 KB APK) targeting `minSdk = 28`, **`targetSdk = 28`** (required so `WifiManager.setWifiEnabled()` works on Android 12 without root or Shizuku).
- Build via `./utilities/scripts/build.sh` (`aapt2` -> `javac -source 11 -target 11` -> `d8` -> `zipalign` -> `apksigner`; uses `build-tools/35.*` if present to avoid `34.0.0` `d8` NPE on JDK 21 anonymous classes).
- Deploy via `./utilities/scripts/adb-deploy.sh [ip:port]`, which installs the APK, grants `WRITE_SETTINGS` via `appops`, appends `UtilitiesAccessibilityService` to `enabled_accessibility_services`, and launches `MainActivity`.

## Source Map
- `utilities/AndroidManifest.xml`: `com.epod.utilities`, `targetSdkVersion="28"`, `WRITE_SETTINGS`, `CHANGE_WIFI_STATE`, `FOREGROUND_SERVICE`, `RECEIVE_BOOT_COMPLETED`, `BIND_ACCESSIBILITY_SERVICE`.
- `utilities/src/com/epod/utilities/MainActivity.java`: E-Ink monochrome UI (numeric `1–255` Off/Low/High inputs that save without live-applying, 60s backlight timeout toggle, Wi-Fi Sleep controls, permission prompts).
- `utilities/src/com/epod/utilities/UtilitiesAccessibilityService.java`: Long-press `KEYCODE_BACK` (350 ms) edge-to-edge **Off / Low / High** `TYPE_ACCESSIBILITY_OVERLAY` bottom sheet; short-press Back via `GLOBAL_ACTION_BACK`; 1×1 `FLAG_WATCH_OUTSIDE_TOUCH` activity watcher + full-screen transparent wake shield that swallows the first tap/key after the 60s timeout to wake only the frontlight.
- `utilities/src/com/epod/utilities/WifiSleepService.java`: Silent `IMPORTANCE_MIN` foreground service listening for `ACTION_SCREEN_OFF`/`ACTION_SCREEN_ON`, scheduling a single `AlarmManager.setExactAndAllowWhileIdle` alarm, respecting manual Wi-Fi off and charging.
- `utilities/src/com/epod/utilities/BrightnessHelper.java`: `Settings.System.SCREEN_BRIGHTNESS` (`1..255`, where `1` = `mActualBacklight 0.0` on MuditaOS K; `0` is ignored by Android 12).
- `utilities/src/com/epod/utilities/Prefs.java`, `BootReceiver.java`, `DisableWifiReceiver.java`: SharedPreferences persistence, boot auto-start, and alarm receiver.

## Non-Negotiable Invariants
- Keep `targetSdkVersion="28"` in `AndroidManifest.xml`—bumping to `29+` breaks `WifiManager.setWifiEnabled()`.
- Keep `canRetrieveWindowContent="false"` in `accessibility_service_config.xml`.
- Always remove the wake shield on `ACTION_SCREEN_OFF`, popup open, timeout disable, and service destroy so touches can never be left blocked.
- Do not dismiss the brightness bottom sheet on the `ACTION_UP` of the same long-press Back that opened it (`backLongPressed` guard).
