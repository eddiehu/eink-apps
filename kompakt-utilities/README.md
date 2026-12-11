# Utilities (`com.epod.utilities`)

Zero-dependency (~29 KB) Mudita Kompakt companion utility providing **Wi-Fi Sleep**, **Quick Brightness** (long-press Back brightness bottom sheet), and **Screen Sleep** without root or Google Mobile Services.

## Features

- **Quick Brightness (Long-Press Back → Brightness Bottom Sheet)**: Hold the physical Back button (~350 ms) anywhere to open a 3-button **Off / Low / High** sheet. Short-press Back passes through via `GLOBAL_ACTION_BACK`. Configure exact `1–255` hardware brightness values (`1` = frontlight completely off, `255` = max) in the **Quick Brightness** section without live-applying while editing.
- **Screen Sleep**: Automatically activates after a configurable period of inactivity (`60s / 2m / 5m / 10m`) regardless of current brightness level (even when brightness is already at **Off**), drops the frontlight to **Off** if above **Off**, and overlays a full-screen touch shield with a compact **"Tap to dismiss"** lock bottom sheet. Tapping anywhere or pressing any key swallows that first input, dismisses Screen Sleep, and restores your prior brightness.
- **Wi-Fi Sleep**: Automatically disables Wi-Fi after a configurable screen-off delay (`Immediate / 15s / 30s / 60s`) to prevent MediaTek `wlan0` idle wakeup storms on noisy networks, and restores Wi-Fi on screen wake while respecting manual Wi-Fi off and charging.

## Build & Deploy

```bash
# Build signed APK (kompakt-utilities/build/utilities.apk)
./kompakt-utilities/scripts/build.sh [--version-code <N>] [--version-name <vN>]

# Build, install, grant WRITE_SETTINGS, enable AccessibilityService, and launch
./kompakt-utilities/scripts/adb-deploy.sh [ip:port]

# Trigger GitHub Actions Obtainium release
./kompakt-utilities/scripts/publish-release.sh [version]
```

Signing automatically checks `kompakt-utilities/keystore.properties` (or `podcasts/keystore.properties` / `EPOD_KEYSTORE_*` env vars) and falls back to an untracked local debug keystore in `kompakt-utilities/build/debug.jks`.
