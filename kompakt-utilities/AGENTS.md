# kompakt-utilities (`com.epod.utilities`)

Zero-dependency pure Android framework Java companion app (~112–148 KB APK) targeting `minSdk = 28`, **`targetSdk = 28`** (required for `WifiManager.setWifiEnabled()` on Android 12 without root/Shizuku).

## Build, Test & Release
- **Build**: `./kompakt-utilities/scripts/build.sh [--release-signing] [--version-code <N>] [--version-name <vN>]` (`aapt2` -> `javac` -> `d8` -> `zipalign` -> `apksigner`; prefers `build-tools/35.*`).
- **Test**: `./kompakt-utilities/scripts/test.sh` (pure Java 11 suites) + `python3 scripts/test-adb-beam-receiver.py` (Python + live Java -> Python E2E). Also invoked via `./scripts/verify.sh kompakt-utilities`.
- **Deploy/Release**: `./kompakt-utilities/scripts/adb-deploy.sh [ip:port]` (grants `WRITE_SETTINGS` + `WRITE_SECURE_SETTINGS`, enables A11y + NotificationListener); `./kompakt-utilities/scripts/publish-release.sh [version]` (tag `kompakt-utilities-vN`).

## Map (`kompakt-utilities/src/com/epod/utilities/`)
- **Shell & UI Kit**: `MainActivity.java` (non-scrolling 2×2 tile grid + Notification Log card, live status & permission banners), `UiKit.java` (monochrome typography, `SplitEndpointBox`, buttons, top bar), `Prefs.java`, `kompakt-utilities/AndroidManifest.xml`, `res/drawable/` (pure `#000000` vectors).
- **Quick Settings, Wireless ADB & ADB Beam**: `QuickSettingsActivity.java`, `QuickToggleController.java`, `WirelessAdbEndpointMonitor.java` (process-wide ref-counted NSD `_adb-tls-connect._tcp.` monitor), `WirelessAdbPolicy.java` (Tailscale `100.64/10`, CLAT reject, `matchesLocalHost`, `ResolveSlotState` 10 s watchdog), `AdbBeamPolicy.java`, `AdbBeamClient.java` (parallel multi-target HTTP/1.1 + HMAC-SHA256), `BeamConfigReceiver.java` (`DUMP`-guarded), `BrightnessScale.java`, `BrightnessHelper.java` (`1–255`, `1` = off on MuditaOS K).
- **Host Beam Scripts** (`scripts/`): `adb-beam-receiver.py` (Tailscale-only HMAC receiver + auto-`adb connect`), `setup-adb-beam.sh`, `test-adb-beam-receiver.py`.
- **Accessibility Sheet & Screen Sleep**: `UtilitiesAccessibilityService.java` (350 ms Back long-press Quick Settings sheet + Screen Sleep wake shield), `AccessibilityBackKeyPolicy.java`, `ScreenSleepActivity.java`.
- **File Transfer & Text Drop**: `FileTransferActivity.java`, `FileTransferService.java` (`IMPORTANCE_LOW` FGS `NOTIF_ID = 1002`, `WifiLock`), `MediaThumbnailProvider.java` (4 MB LRU, `Semaphore(2)`), plus pure-Java HTTP/1.1 server & QR core (`FileTransferServer.java`, `FileTransferWebSpa.java`, `HttpCodecAndJson.java`, `HttpSecurityGuards.java`, `PinSessionAuth.java`, `QrEncoder.java`).
- **Wi-Fi Sleep & Notification Log**: `WifiSleepActivity.java`, `WifiSleepService.java`, `WifiSleepPolicy.java`, `BootReceiver.java`, `DisableWifiReceiver.java`; `NotificationLogActivity.java`, `UtilitiesNotificationListener.java`, `NotificationLogStore.java` (100-entry ring buffer + async TSV).
- **Tests** (`kompakt-utilities/test/com/epod/utilities/`): `BrightnessScaleTest`, `FileTransferCoreTest`, `NotificationLogStoreTest`, `ServicePolicyTest`, `WirelessAdbPolicyTest`, `AdbBeamTest`.

## Non-Negotiable Invariants
- Keep `targetSdkVersion="28"` in `AndroidManifest.xml` (29+ breaks `WifiManager.setWifiEnabled()` and File Transfer shared storage).
- Keep `canRetrieveWindowContent="false"` in `accessibility_service_config.xml`.
- Always remove the wake shield on `ACTION_SCREEN_OFF`, popup open, timeout disable, and service destroy; never dismiss Quick Settings on the opening Back long-press `ACTION_UP` (`backLongPressed` guard).
- Keep all policy/server/store core classes (`FileTransferServer.java`, `FileTransferWebSpa.java`, `HttpCodecAndJson.java`, `HttpSecurityGuards.java`, `PinSessionAuth.java`, `QrEncoder.java`, `BrightnessScale.java`, `NotificationLogStore.java`, `WifiSleepPolicy.java`, `AccessibilityBackKeyPolicy.java`, `WirelessAdbPolicy.java`, `AdbBeamPolicy.java`, `AdbBeamClient.java`) pure Java 11 (zero Android imports).
- Keep background polling at 0 Hz when screen-off or when Quick Settings surfaces are closed (`WirelessAdbEndpointMonitor.stop()`). Guard single-slot `NsdManager.resolveService` with the 10 s `ResolveSlotState` watchdog so dropped API 31 callbacks cannot wedge discovery.
- `WifiSleepService.disableWifiNow()` must keep Wi-Fi on while `FileTransferService.isRunning()` is true.
