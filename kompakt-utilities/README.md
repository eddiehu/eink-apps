# Utilities (`com.epod.utilities`)

Zero-dependency Mudita Kompakt companion utility providing **File Transfer** (local Wi-Fi / Direct Hotspot HTTP browser & text drop), **Quick Settings** (long-press Back brightness presets, Tailscale & Wireless Debugging toggles with live `ip:port` copy), **Screen Sleep**, **Wi-Fi Sleep**, and **Notification Log** without root or Google Mobile Services.

## Interface

The app uses a 2-stage monochrome E-Ink UI sized for the Mudita Kompakt (`320×533 dp`):
- **Home Screen**: Non-scrolling 2×2 grid of square feature tiles (`File Transfer`, `Quick Settings`, `Screen Sleep`, `Wi-Fi Sleep`) plus a full-width **Notification Log** card and conditional permission banners when missing.
- **Dedicated Config Pages**: Tapping any tile opens its focused configuration page with a `← Back` header.

## Features

- **File Transfer**: Built-in HTTP/1.1 browser file manager starting at `/storage/emulated/0` root with top-bar Clipboard, `+` upload, and Refresh icon buttons (plus page drag-and-drop), on-device image/video/audio thumbnails in the file list, inline lightbox preview for images, video, and audio (with Prev/Next & arrow-key navigation), Range downloads, multi-select ZIP download & bulk delete, tappable column header sorting (Name / Size / Modified), folder creation/deletion, browser Back directory history (`#/...`), and **Text Drop** clipboard modal:
  - **Local Wi-Fi**: Serves files on port `8080–8089` over your current Wi-Fi network (and any active local/Tailscale interfaces) with a `[QR Code]` / `[Text Drop]` tabbed running view. Defaults to a random 4-digit PIN (`Random / Custom / Off`).
  - **Direct Hotspot**: Starts an Android `LocalOnlyHotspot` for direct device-to-device transfers when no shared Wi-Fi is available (requires Location permission & Location Services enabled). Provides a `[1. Wi-Fi]` / `[2. URL]` / `[Text]` tabbed running view and defaults PIN to `Off` (configurable).
  - **Auto-Stop & Wi-Fi Guard**: Configurable idle auto-stop (`5m / 15m / 30m / Never`, default `15m`) and keeps Wi-Fi on during active transfers even when **Wi-Fi Sleep** is enabled.
- **Quick Settings (Long-Press Back → Quick Settings Bottom Sheet)**: Can be toggled `ON` / `OFF` in **Quick Settings** (when `OFF`, Back passes through natively without interception). When `ON`, hold the physical Back button (~350 ms) anywhere to open a monochrome sheet with:
  - **Brightness**: 4-button **Off / Low / Medium / High** row (defaults `1 / 4 / 8 / 14`) configurable via perceptual logarithmic sliders (`1–255`, `1` = frontlight completely off) without live-applying while sliding.
  - **Tailscale & Wireless ADB Segmented Rows**: Dedicated **Tailscale** (`com.tailscale.ipn`) and **Wireless ADB** (`adb_wifi_enabled`, requires one-time `WRITE_SECURE_SETTINGS` grant via `adb`) rows with explicit `[ Off | On ]` segmented toggles that update live without dismissing the sheet.
  - **Always-Visible Split `IP:Port` Box**: Discovers `_adb-tls-connect._tcp.` via mDNS/NSD (verified against local interface addresses, preferring Tailscale `100.64.0.0/10` when VPN is active or Wi-Fi LAN IPv4 otherwise, rejecting CLAT `192.0.0.0/29`), always uses a fixed two-line layout (`IP:Port` label above `Disabled`, resolving status, or `<ip>:<port>`) so toggling Wireless ADB never shifts the sheet, lets you tap the left side to copy (`IP:Port · Copied` flash), and shows a divided right-side sync-ring Beam status/trigger glyph (empty = ready, `•••` = beaming, `✓` = beamed, `!` = retry/ADB off) when Tailscale ADB + Beam target are ready.
- **ADB Beam over Tailscale**: Automatically or manually beams your Kompakt's active Tailscale Wireless ADB `ip:port` in parallel to up to 4 Tailscale host targets (each with its own `host`, `port`, optional `label`, and 256-bit shared token) over Tailscale (`100.64.0.0/10`) using HMAC-SHA256 signed raw-socket HTTP/1.1 requests. Each host is beamed independently so an offline host never blocks delivery to reachable hosts, with live summary feedback (`Beamed 2/2`, `Beamed 1/2`, per-target status rows):
  - Run `./scripts/setup-adb-beam.sh` on each Linux host (with `--no-provision` if Kompakt is not yet attached over ADB) to generate a `0600` 256-bit shared token at `~/.config/epod-kompakt/beam-token`, start `epod-adb-beam.service` (`scripts/adb-beam-receiver.py`), and upsert that host onto Kompakt without overwriting existing targets (pass `--replace` to overwrite).
  - Manage targets or toggle **Auto-Beam over Tailscale** anytime in **Quick Settings → ADB Beam (Tailscale)**. On receipt, each host receiver writes the endpoint to `~/.cache/epod-kompakt/adb-endpoint` and runs `adb connect <ip:port>` automatically; `./scripts/adb-common.sh` also uses the beamed endpoint as a fallback when no ADB target is explicitly passed.
- **Screen Sleep**: Automatically activates after a configurable period of inactivity (`60s / 2m / 5m / 10m`) regardless of current brightness level (even when brightness is already at **Off**), drops the frontlight to **Off** if above **Off**, and overlays a full-screen touch shield with a centered **"Tap to dismiss"** lock popup. Tapping anywhere or pressing any key swallows that first input, dismisses Screen Sleep, and restores your prior brightness.
- **Wi-Fi Sleep**: Automatically disables Wi-Fi after a configurable screen-off delay (`Immediate / 15s / 30s / 60s`) to prevent MediaTek `wlan0` idle wakeup storms on noisy networks, and restores Wi-Fi on screen wake while respecting manual Wi-Fi off and charging.
- **Notification Log**: Captures posted notifications locally via `NotificationListenerService` (100-entry ring buffer persisted on-device, automatically seeding currently active notifications into `All` when connected or when `Logging` is turned `ON`) with a scrollable E-Ink viewer (`All` / `Pings` / `Active` tabs), `[PING]`/`[ALERT]`/`[ONGOING]` badges, expandable channel/importance details, a shortcut to each app's notification settings, `Logging: ON/OFF` toggle, and 2-tap `Clear`.

## Build & Deploy

```bash
# Build signed APK (kompakt-utilities/build/utilities.apk)
./kompakt-utilities/scripts/build.sh [--version-code <N>] [--version-name <vN>]

# Build, install, grant WRITE_SETTINGS + WRITE_SECURE_SETTINGS, enable AccessibilityService & NotificationListener, and launch
./kompakt-utilities/scripts/adb-deploy.sh [ip:port]

# Trigger GitHub Actions Obtainium release
./kompakt-utilities/scripts/publish-release.sh [version]
```

Signing automatically checks `kompakt-utilities/keystore.properties` (or `podcasts/keystore.properties` / `EPOD_KEYSTORE_*` env vars), failing fast if a configured keystore file is missing, and otherwise persists a local debug fallback keystore at `${XDG_CACHE_HOME:-$HOME/.cache}/epod-kompakt-utilities/debug.jks`.
