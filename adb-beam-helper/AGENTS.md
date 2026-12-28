# adb-beam-helper (`com.epod.adbbeam`) Agent Instructions

## Architecture & Build
- Zero-dependency Android framework Java app (`minSdk = 30`, `targetSdk = 34`, `usesCleartextTraffic = false`) for Tasker-triggered and Quick Settings Tile Wireless ADB beaming over Tailscale on standard Android 11–16 devices (e.g., Galaxy Z Fold 8).
- Directly compiles and reuses pure Java 11 core classes from `kompakt-utilities/src/com/epod/utilities/`: `WirelessAdbPolicy.java`, `AdbBeamPolicy.java`, `AdbBeamClient.java` (zero protocol duplication).
- Build: `./adb-beam-helper/scripts/build.sh [--release-signing] [--version-code <N>] [--version-name <vN>]` (`aapt2` -> `javac` -> `d8 --min-api 30` -> `zipalign` -> `apksigner`).
- Test: `./adb-beam-helper/scripts/test.sh` (`BeamRunPolicyTest`) + `python3 scripts/test-adb-beam-receiver.py` (multi-device per-peer receiver tests + Java->Python E2E).
- Deploy/Provision: `./adb-beam-helper/scripts/adb-deploy.sh [target]`; `./scripts/setup-adb-beam.sh [--primary-peer <kompakt-ip>] [--device <target>]` auto-detects `com.epod.adbbeam`.

## Source Map (`adb-beam-helper/src/com/epod/adbbeam/`)
- `BeamRunPolicy.java`: Pure Java 11 (zero Android imports) precondition gating (`NO_TARGETS`/`ADB_OFF`/`WIFI_OFF`/`TAILSCALE_OFF`/`NO_TAILSCALE_IP`/`READY`), 15s same-endpoint dedup cooldown, delay clamping (`0..3000 ms`), relative age formatting, target status TSV codec, Tasker intent summary.
- `BeamPrefs.java`: Private SharedPreferences store for targets (`AdbBeamPolicy`), cached ADB port, last run summary/endpoint/per-target statuses, and optional Tasker toast toggle.
- `NetworkInspect.java`: `Settings.Global.adb_wifi_enabled`, Wi-Fi/VPN transport checks, `NetworkInterface` enumeration, `100.64.0.0/10` Tailscale IP lookup, localhost TCP probe.
- `LocalAdbPortResolver.java`: Bounded one-shot `_adb-tls-connect._tcp.` `NsdManager` resolver (API 34+ `registerServiceInfoCallback` + API 30–33 serialized `resolveService` fallback, strict local-host match + localhost TCP probe, cached-port fallback, guaranteed listener cleanup).
- `BeamRunner.java`: Single-flight async orchestrator combining preconditions, `LocalAdbPortResolver`, cooldown dedup, `AdbBeamClient.sendBeamBatch`, persistence, optional toast, and Tile/Activity callbacks.
- `BeamTriggerReceiver.java`: Exported `ACTION_BEAM_NOW` receiver invoked by Tasker; flexible typed/string extra parsing (`force`, `delay_ms`, `toast`); `goAsync()` with hard `8500 ms` ANR guard; never accepts target hosts/tokens.
- `BeamConfigReceiver.java`: `DUMP`-guarded `ACTION_CONFIGURE_ADB_BEAM` receiver matching `scripts/setup-adb-beam.sh`.
- `BeamTileService.java`: Quick Settings Tile (`ADB Beam`) displaying live precondition/outcome subtitle and triggering forced beams on tap.
- `MainActivity.java`: Minimal DayNight status, manual beam, target list/add/remove, toast toggle, and copyable Tasker intent reference UI.

## Non-Negotiable Invariants
- Keep `BeamRunPolicy.java` pure Java 11 (zero Android imports).
- Keep `BeamTriggerReceiver` read-only for configuration (never mutate targets/tokens from `ACTION_BEAM_NOW`) and always finish `PendingResult` before Android's 10s broadcast ANR limit (`8500 ms` hard deadline).
- Keep `BeamConfigReceiver` guarded by `android:permission="android.permission.DUMP"`.
- Zero persistent background services or idle polling (0% idle battery).
