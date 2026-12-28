# kompakt-utilities (`com.epod.utilities`) Agent Instructions

## Architecture & Build
- Pure Android framework Java app (zero Gradle/third-party deps) targeting `minSdk = 28`, **`targetSdk = 28`** (required for `WifiManager.setWifiEnabled()` on Android 12 without root/Shizuku).
- Build: `./kompakt-utilities/scripts/build.sh [--release-signing] [--version-code <N>] [--version-name <vN>]` (`aapt2` -> `javac` -> `d8` -> `zipalign` -> `apksigner`; prefers `build-tools/35.*`).
- Test: `./kompakt-utilities/scripts/test.sh` (`BrightnessScaleTest`, `FileTransferCoreTest`, `NotificationLogStoreTest`, `ServicePolicyTest`, `WirelessAdbPolicyTest`, `AdbBeamTest`) + `python3 scripts/test-adb-beam-receiver.py` (Python + live Java->Python E2E).
- Deploy/Release: `./kompakt-utilities/scripts/adb-deploy.sh [ip:port]` (grants `WRITE_SETTINGS` + `WRITE_SECURE_SETTINGS`, enables A11y + NotificationListener); `./kompakt-utilities/scripts/publish-release.sh [version]` (tag `kompakt-utilities-vN`, asset `epod-kompakt-utilities-vN.apk`).

## Source Map (`kompakt-utilities/src/com/epod/utilities/` unless noted)
- `kompakt-utilities/AndroidManifest.xml`: `targetSdkVersion="28"`, permissions (`WRITE_SETTINGS`, `WRITE_SECURE_SETTINGS`, `CHANGE_WIFI_STATE`, `ACCESS_FINE_LOCATION`, `FOREGROUND_SERVICE`, `RECEIVE_BOOT_COMPLETED`, `BIND_ACCESSIBILITY_SERVICE`, `BIND_NOTIFICATION_LISTENER_SERVICE`), `DUMP`-guarded `BeamConfigReceiver`.
- `MainActivity.java`: Non-scrolling 2×2 tile grid + full-width **Notification Log** card, live status, permission banners.
- `UiKit.java`: Monochrome helpers, typography (`FONT_DISPLAY`..`FONT_BADGE`), `SplitEndpointBox` (`makeText`, `makeButton`, `enableAutoSize`, `dp`, `makeBorderBox`, `makeTopBar`, `styleToggle`).
- `QuickSettingsActivity.java`, `QuickToggleController.java`, `WirelessAdbEndpointMonitor.java`, `WirelessAdbPolicy.java`, `AdbBeamPolicy.java`, `AdbBeamClient.java`, `BeamConfigReceiver.java`, `BrightnessScale.java`: **Quick Settings** (sheet toggle, Tailscale + Wireless ADB toggles, NSD `_adb-tls-connect._tcp.` `SplitEndpointBox`, multi-target **ADB Beam** up to 4 per-host targets with parallel `sendBeamBatch` + legacy migration, `1–255` **Off/Low/Med/High**); pure Java 11 `WirelessAdbPolicy` (`100.64/10`, CLAT reject, `matchesLocalHost`), `AdbBeamPolicy`/`AdbBeamClient` (HTTP/1.1 + HMAC-SHA256), `BrightnessScale`.
- `scripts/adb-beam-receiver.py`, `scripts/setup-adb-beam.sh`, `scripts/test-adb-beam-receiver.py`: Tailscale-only HMAC ADB beam receiver (`epod-adb-beam.service`, auto-`adb connect`, `~/Android/Sdk/platform-tools/adb` fallback, `~/.cache/epod-kompakt/adb-endpoint`; `setup-adb-beam.sh` upserts by host).
- `ScreenSleepActivity.java`, `WifiSleepActivity.java`: **Screen Sleep** (`ON/OFF`, `60s..10m`) and **Wi-Fi Sleep** (`ACTIVE/PAUSED`, `Immediate..60s`, charging guard).
- `FileTransferActivity.java`, `FileTransferService.java`, `MediaThumbnailProvider.java`: Wi-Fi / `LocalOnlyHotspot` UI (`168dp` QR, `Text Drop`, PIN, idle auto-stop), `IMPORTANCE_LOW` FGS (`NOTIF_ID = 1002`), `WifiLock`, `4 MB` thumb cache (`Semaphore(2)`).
- `FileTransferServer.java`, `FileTransferWebSpa.java`, `HttpCodecAndJson.java`, `HttpSecurityGuards.java`, `PinSessionAuth.java`, `QrEncoder.java`: Pure Java 11 HTTP/1.1 file/text-drop server (SPA HTML, HTTP/JSON codec, canonical/CSRF/DNS guards, PIN+rate-limit auth, Range, `/api/thumb` ETag, chunked ZIP, atomic uploads) & QR encoder (v1..10, ECC M).
- `NotificationLogActivity.java`: Scrollable log (`All` / `Pings` / `Active`, `Logging: ON/OFF`, 2-tap `Clear`, expandable details).
- `UtilitiesNotificationListener.java`, `NotificationLogStore.java`: `NotificationListenerService` (`syncActiveIntoLog` on connect/`Logging: ON`, async TSV persistence) & pure Java 11 100-entry ring buffer.
- `kompakt-utilities/test/com/epod/utilities/`: Pure-JVM suites (`FileTransferCoreTest`, `BrightnessScaleTest`, `NotificationLogStoreTest`, `ServicePolicyTest`, `WirelessAdbPolicyTest`, `AdbBeamTest`).
- `UtilitiesAccessibilityService.java`, `AccessibilityBackKeyPolicy.java`: 350 ms Back long-press **Quick Settings** sheet (4 brightness presets, Tailscale/ADB segmented toggles, `SplitEndpointBox`; stops `WirelessAdbEndpointMonitor` on dismiss/screen-off/interrupt/destroy); `FLAG_WATCH_OUTSIDE_TOUCH` + **Screen Sleep** shield & `ic_lock`.
- `kompakt-utilities/res/drawable/`: Pure `#000000` vectors (`ic_file_transfer.xml`, `ic_quick_settings.xml`, `ic_screen_sleep.xml`, `ic_wifi_sleep.xml`, `ic_notifications.xml`, `ic_lock.xml`, `ic_beam_ready.xml`, `ic_beam_beaming.xml`, `ic_beam_beamed.xml`, `ic_beam_error.xml`).
- `WifiSleepService.java`, `WifiSleepPolicy.java`, `BrightnessHelper.java`, `Prefs.java`, `BootReceiver.java`, `DisableWifiReceiver.java`: Screen-off Wi-Fi alarm, `1..255` brightness helper (`1` = off on MuditaOS K), SharedPreferences, boot/alarm receivers.

## Non-Negotiable Invariants
- Keep `targetSdkVersion="28"` in `AndroidManifest.xml` (29+ breaks `WifiManager.setWifiEnabled()` and File Transfer shared storage).
- Keep `canRetrieveWindowContent="false"` in `accessibility_service_config.xml`.
- Always remove the wake shield on `ACTION_SCREEN_OFF`, popup open, timeout disable, and service destroy.
- Do not dismiss the Quick Settings bottom sheet on the `ACTION_UP` of the long-press Back that opened it (`backLongPressed` guard).
- Keep `FileTransferServer.java`, `FileTransferWebSpa.java`, `HttpCodecAndJson.java`, `HttpSecurityGuards.java`, `PinSessionAuth.java`, `QrEncoder.java`, `BrightnessScale.java`, `NotificationLogStore.java`, `WifiSleepPolicy.java`, `AccessibilityBackKeyPolicy.java`, `WirelessAdbPolicy.java`, `AdbBeamPolicy.java`, and `AdbBeamClient.java` pure Java 11 (zero Android imports).
- Keep background polling at 0 Hz when screen-off or when Quick Settings sheet/activity is closed (`WirelessAdbEndpointMonitor.stop()`).
- `WifiSleepService.disableWifiNow()` must keep Wi-Fi on while `FileTransferService.isRunning()` is true.
