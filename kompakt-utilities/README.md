# Utilities (`com.epod.utilities`)

Zero-dependency (~29 KB) Mudita Kompakt companion utility providing **Wi-Fi Sleep**, a **long-press Back brightness bottom sheet**, and a **60-second backlight timeout** without root or Google Mobile Services.

## Features

- **Long-Press Back → Brightness Bottom Sheet**: Hold the physical Back button (~350 ms) anywhere to open a 3-button **Off / Low / High** sheet. Short-press Back passes through via `GLOBAL_ACTION_BACK`.
- **Configurable 1–255 Presets**: Set exact hardware brightness values (`1` = frontlight completely off, `255` = max) in the app without live-applying while editing.
- **60s Backlight Timeout**: Automatically drops the frontlight to your **Off** level after 60 seconds of inactivity (only when current brightness is above **Off**) while leaving the screen awake. Toggle **First tap wakes light only** to choose whether the first tap/key wakes only the backlight or also interacts with the underlying app.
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
