# kompakt-utilities (`com.epod.utilities`) Agent Instructions

## Architecture & Build
- Pure Android framework Java app (zero Gradle/third-party deps) targeting `minSdk = 28`, **`targetSdk = 28`** (required for `WifiManager.setWifiEnabled()` on Android 12 without root/Shizuku).
- Build: `./kompakt-utilities/scripts/build.sh [--release-signing] [--version-code <N>] [--version-name <vN>]` (`aapt2` -> `javac -source 11 -target 11` -> `d8` -> `zipalign` -> `apksigner`; prefers `build-tools/35.*` to avoid `34.0.0` `d8` NPE on JDK 21).
- Test: `./kompakt-utilities/scripts/test.sh` (pure Java 11 compile+run into `mktemp -d` for `BrightnessScaleTest`, `FileTransferCoreTest`, `NotificationLogStoreTest`, `ServicePolicyTest`, `WirelessAdbPolicyTest`).
- Deploy: `./kompakt-utilities/scripts/adb-deploy.sh [ip:port]` (installs APK, grants `WRITE_SETTINGS` + `WRITE_SECURE_SETTINGS`, enables `UtilitiesAccessibilityService` + `UtilitiesNotificationListener`, launches `MainActivity`).
- Release: `./kompakt-utilities/scripts/publish-release.sh [version]` (triggers `.github/workflows/release-kompakt-utilities.yml`, tag `kompakt-utilities-vN`, asset `epod-kompakt-utilities-vN.apk`).

## Source Map (`kompakt-utilities/src/com/epod/utilities/` unless noted)
- `kompakt-utilities/AndroidManifest.xml`: `targetSdkVersion="28"`, permissions (`WRITE_SETTINGS`, `WRITE_SECURE_SETTINGS`, `CHANGE_WIFI_STATE`, `ACCESS_FINE_LOCATION`, `FOREGROUND_SERVICE`, `RECEIVE_BOOT_COMPLETED`, `BIND_ACCESSIBILITY_SERVICE`, `BIND_NOTIFICATION_LISTENER_SERVICE`).
- `MainActivity.java`: Non-scrolling 2×2 tile grid (`SquareTileLayout` + File Transfer inversion) + full-width **Notification Log** card, live status, permission banners.
- `UiKit.java`: Monochrome E-Ink helpers & shared role-based typography (`FONT_DISPLAY`/`TITLE`/`HEADING`/`BUTTON`/`BODY`/`CAPTION`/`BADGE`, `makeText`, `makeButton`, `enableAutoSize`, `dp`, `makeBorderBox`, `makeTopBar`, `styleToggle`, `makeNotificationAccessButton`, `openAppNotificationSettings`, permission buttons).
- `QuickSettingsActivity.java`, `QuickToggleController.java`, `WirelessAdbPolicy.java`, `BrightnessScale.java`: **Quick Settings** (`Quick Settings Sheet: ON/OFF`, live **Tailscale** + **Wireless ADB** toggles, NSD `_adb-tls-connect._tcp.` `ip:port` + `Copy`, `1–255` **Off/Low/Medium/High** sliders); pure Java 11 `WirelessAdbPolicy` (Tailscale `100.64/10`, CLAT `192.0.0.0/29` rejection, `matchesLocalHost` IPv4/IPv6 guard) and Weber-Fechner `BrightnessScale`.
- `ScreenSleepActivity.java`, `WifiSleepActivity.java`: **Screen Sleep** (`ON/OFF`, `60s/2m/5m/10m`) and **Wi-Fi Sleep** (`ACTIVE/PAUSED`, `Immediate/15s/30s/60s`, charging guard).
- `FileTransferActivity.java`, `FileTransferService.java`, `MediaThumbnailProvider.java`: Wi-Fi / `LocalOnlyHotspot` UI (`168dp` QR, `Text Drop`, PIN, idle auto-stop), `IMPORTANCE_LOW` foreground service (`NOTIF_ID = 1002`), `WifiLock`, `4 MB` thumbnail cache (`Semaphore(2)`).
- `FileTransferServer.java`, `QrEncoder.java`: Pure Java 11 HTTP/1.1 file/text-drop server (canonical guard, PIN + rate limit, Range, `/api/thumb` ETag, chunked ZIP, atomic uploads) & QR encoder (v1..10, ECC M).
- `NotificationLogActivity.java`: Scrollable E-Ink log (`ListView` below pinned header/controls/tabs; `All` / `Pings` / `Active` tabs, `Logging: ON/OFF`, 2-tap `Clear`, expandable channel/importance/app-settings details).
- `UtilitiesNotificationListener.java`, `NotificationLogStore.java`: `NotificationListenerService` (seeds active notifications into `All` via `syncActiveIntoLog` on connect & `Logging: ON` toggle, label cache, single-thread async TSV persistence); pure Java 11 store (100-entry ring buffer, smart dedup, `mergeActive`, `classifyAlert`).
- `kompakt-utilities/test/com/epod/utilities/`: Pure-JVM tests (`FileTransferCoreTest.java`, `BrightnessScaleTest.java`, `NotificationLogStoreTest.java`, `ServicePolicyTest.java`, `WirelessAdbPolicyTest.java`).
- `UtilitiesAccessibilityService.java`, `AccessibilityBackKeyPolicy.java`: Long-press `KEYCODE_BACK` (350 ms) **Quick Settings** sheet (brightness presets + Tailscale/Wireless ADB toggles + live `ip:port` copy, stopping `WirelessAdbEndpointMonitor` on dismiss/screen-off/interrupt/destroy); `FLAG_WATCH_OUTSIDE_TOUCH` + **Screen Sleep** touch shield & `ic_lock` popup.
- `kompakt-utilities/res/drawable/`: Pure `#000000` 24×24dp vectors (`ic_file_transfer.xml`, `ic_quick_settings.xml`, `ic_screen_sleep.xml`, `ic_wifi_sleep.xml`, `ic_notifications.xml`, `ic_lock.xml`).
- `WifiSleepService.java`, `WifiSleepPolicy.java`, `BrightnessHelper.java`, `Prefs.java`, `BootReceiver.java`, `DisableWifiReceiver.java`: Screen-off Wi-Fi alarm, `1..255` brightness helper (`1` = off on MuditaOS K), SharedPreferences, boot/alarm receivers.

## Non-Negotiable Invariants
- Keep `targetSdkVersion="28"` in `AndroidManifest.xml` (29+ breaks `WifiManager.setWifiEnabled()` and File Transfer shared storage).
- Keep `canRetrieveWindowContent="false"` in `accessibility_service_config.xml`.
- Always remove the wake shield on `ACTION_SCREEN_OFF`, popup open, timeout disable, and service destroy.
- Do not dismiss the Quick Settings bottom sheet on the `ACTION_UP` of the long-press Back that opened it (`backLongPressed` guard).
- Keep `FileTransferServer.java`, `QrEncoder.java`, `BrightnessScale.java`, `NotificationLogStore.java`, `WifiSleepPolicy.java`, `AccessibilityBackKeyPolicy.java`, and `WirelessAdbPolicy.java` pure Java 11 (zero Android imports).
- Keep background polling at 0 Hz when screen-off or when Quick Settings sheet/activity is closed (`WirelessAdbEndpointMonitor.stop()`).
- `WifiSleepService.disableWifiNow()` must keep Wi-Fi on while `FileTransferService.isRunning()` is true.
