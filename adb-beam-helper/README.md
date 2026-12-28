# ADB Beam Helper (`com.epod.adbbeam`)

Lightweight, zero-dependency Tailscale Wireless ADB beam helper for standard Android 11–16 devices (e.g., Galaxy Z Fold 8) triggered by **Tasker** or a **Quick Settings Tile** with **0% idle background battery usage**.

Reuses the exact HMAC-SHA256 protocol, `100.64.0.0/10` Tailscale validation, and parallel multi-target raw-socket client from `kompakt-utilities` (`AdbBeamPolicy`, `AdbBeamClient`, `WirelessAdbPolicy`) and talks directly to the same `epod-adb-beam.service` receiver on your Linux hosts (`elitedesk-server`, `steammachine`, etc.).

## How It Works

1. **Tasker watches your conditions** (`VPN Connected` + `Wi-Fi Connected` + `Custom Setting: Global adb_wifi_enabled = 1`) and fires a single explicit broadcast (`com.epod.adbbeam.ACTION_BEAM_NOW`).
2. **`BeamTriggerReceiver`** wakes briefly via `goAsync()` (hard 8.5s ceiling, zero foreground service / persistent notification):
   - Verifies Wireless ADB is on, Wi-Fi is connected, and an active `tun*`/`tailscale*` interface has a canonical `100.64.0.0/10` Tailscale IPv4 address (automatically ignoring non-Tailscale VPNs).
   - Resolves the device's local `_adb-tls-connect._tcp.` port via Android's native `NsdManager` (API 34+ `registerServiceInfoCallback` + local interface verification + localhost TCP probe).
   - Skips redundant duplicate beams for the same `ip:port` within a 15-second cooldown (unless `force=true` or triggered manually).
   - Beams `<tailscale-ip>:<port>` in parallel to up to 4 configured Tailscale hosts (`elitedesk-server`, `steammachine`, etc.) so an offline host never blocks delivery to reachable hosts.
3. **Host receiver** (`scripts/adb-beam-receiver.py`) verifies the HMAC-SHA256 signature, writes per-peer endpoint caches (`~/.cache/epod-kompakt/peers/<tailscale-ip>.endpoint` and `adb-endpoints.json`), and automatically runs `adb connect <tailscale-ip>:<port>`.

## Build, Install & Provision

```bash
# 1. Run pure-JVM unit tests
./adb-beam-helper/scripts/test.sh

# 2. Build signed APK (adb-beam-helper/build/adb-beam-helper.apk)
./adb-beam-helper/scripts/build.sh

# 3. Install on Z Fold 8 over ADB and launch once (clears Android stopped state)
./adb-beam-helper/scripts/adb-deploy.sh [adb-target]

# 4. Provision each Linux host (run on elitedesk-server AND steammachine while Z Fold 8 is attached over ADB)
#    --primary-peer pins legacy ~/.cache/epod-kompakt/adb-endpoint to Kompakt so Z Fold 8 never overwrites it.
./scripts/setup-adb-beam.sh --primary-peer 100.78.49.72 --device <zfold8-adb-target>
```

> **One-time ADB pairing:** Ensure Z Fold 8 has been paired once (`adb pair`) with each Linux host (or shares `~/.android/adbkey`) so `adb connect` authorizes silently on receipt.

## Tasker Setup (60 seconds)

Create **1 Profile** with **3 AND contexts**:
1. **State → Net → VPN Connected**
2. **State → Net → Wi-Fi Connected**
3. **State → System → Custom Setting**
   - Type: `Global`
   - Name: `adb_wifi_enabled`
   - Value: `1`

Attach **1 Enter Task** with a single **System → Send Intent** action:
- **Action:** `com.epod.adbbeam.ACTION_BEAM_NOW`
- **Cat:** `None`
- **Extra:** `delay_ms:1500` *(gives `adbd` ~1.5s to finish binding its TLS port on Wi-Fi reconnect or ADB toggle; optional `toast:true` to show a quick confirmation toast)*
- **Package:** `com.epod.adbbeam`
- **Class:** `com.epod.adbbeam.BeamTriggerReceiver`
- **Target:** `Broadcast Receiver`

> **Samsung One UI tip:** Set **ADB Beam** battery usage to **Unrestricted** (Settings → Apps → ADB Beam → Battery) so One UI never puts the helper into Deep Sleeping state and blocks Tasker's broadcast.

## Manual Testing & Quick Settings Tile

- **Quick Settings Tile:** Add the **ADB Beam** tile to your One UI Quick Panel to view status and trigger a forced beam with one tap.
- **ADB test trigger:**
  ```bash
  adb -s <zfold8> shell am broadcast \
    -n com.epod.adbbeam/.BeamTriggerReceiver \
    -a com.epod.adbbeam.ACTION_BEAM_NOW \
    --ez force true --ez toast true
  ```
