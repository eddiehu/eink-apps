# Utilities (`com.epod.utilities`)

Zero-dependency Mudita Kompakt companion utility providing **File Transfer** (local Wi-Fi / Direct Hotspot HTTP browser & text drop), **Quick Brightness** (long-press Back brightness bottom sheet), **Screen Sleep**, and **Wi-Fi Sleep** without root or Google Mobile Services.

## Interface

The app uses a 2-stage monochrome E-Ink UI sized for the Mudita Kompakt (`320×533 dp`):
- **Home Grid**: Non-scrolling 2×2 grid of square feature tiles with vector icons and `ON` / `OFF` status labels (`File Transfer`, `Quick Brightness`, `Screen Sleep`, `Wi-Fi Sleep`), plus conditional permission banners when missing.
- **Dedicated Config Pages**: Tapping any tile opens its focused configuration page with a `← Back` header.

## Features

- **File Transfer**: Built-in HTTP/1.1 browser file manager starting at `/storage/emulated/0` root with top-bar Clipboard, `+` upload, and Refresh icon buttons (plus page drag-and-drop), Range downloads, multi-select ZIP download & bulk delete, folder creation/deletion, browser Back directory history (`#/...`), and **Text Drop** clipboard modal:
  - **Local Wi-Fi**: Serves files on port `8080–8089` over your current Wi-Fi network (and any active local/Tailscale interfaces) with an E-Ink QR code to open the URL. Defaults to a random 4-digit PIN (`Random / Custom / Off`).
  - **Direct Hotspot**: Starts an Android `LocalOnlyHotspot` for direct device-to-device transfers when no shared Wi-Fi is available (requires Location permission & Location Services enabled). Provides a `[1. Join Wi-Fi]` / `[2. Open URL]` QR toggle and defaults PIN to `Off` (configurable).
  - **Auto-Stop & Wi-Fi Guard**: Configurable idle auto-stop (`5m / 15m / 30m / Never`, default `15m`) and keeps Wi-Fi on during active transfers even when **Wi-Fi Sleep** is enabled.
- **Quick Brightness (Long-Press Back → Brightness Bottom Sheet)**: Can be toggled `ON` / `OFF` in **Quick Brightness** (when `OFF`, Back passes through natively without interception). When `ON`, hold the physical Back button (~350 ms) anywhere to open a 3-button **Off / Low / High** sheet. Short-press Back passes through via `GLOBAL_ACTION_BACK`. Configure exact `1–255` hardware brightness values (`1` = frontlight completely off, `255` = max) in the **Quick Brightness** section without live-applying while editing.
- **Screen Sleep**: Automatically activates after a configurable period of inactivity (`60s / 2m / 5m / 10m`) regardless of current brightness level (even when brightness is already at **Off**), drops the frontlight to **Off** if above **Off**, and overlays a full-screen touch shield with a centered **"Tap to dismiss"** lock popup. Tapping anywhere or pressing any key swallows that first input, dismisses Screen Sleep, and restores your prior brightness.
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
