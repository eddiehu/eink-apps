---
name: epod-device-ops
description: Runbooks for building, deploying over adb, benchmarking, previewing 480x800 Kompakt layouts, and publishing Obtainium GitHub Releases for epod-apps (reader, podcasts, music). Use when sideloading APKs, debugging adb or signing failures, running perf-check, or cutting releases.
---

# epod Device Ops & Release Runbooks

## 1. Prerequisites & Signing
- **Shared Keystore**: Local `adb` installs and Obtainium GitHub Releases MUST use the same `epod` signing key (`<app>/keystore.properties` or `EPOD_KEYSTORE_FILE`, `EPOD_KEYSTORE_PASSWORD`, `EPOD_KEY_ALIAS`, `EPOD_KEY_PASSWORD`).
- **Toolchain Env** (if `java` / `adb` are not on `$PATH`): scripts auto-check `/tmp/android-toolchain/jdk17` and `/tmp/android-toolchain/android-sdk` (or `local.properties` `sdk.dir`). In fresh git worktrees without `local.properties`, export `ANDROID_HOME=/tmp/android-toolchain/android-sdk`.

## 2. Local Deploy (`adb-deploy.sh`)
```bash
# Release build (R8-minified, epod-signed), install, and launch MainActivity
./reader/scripts/adb-deploy.sh [ip:port]
./podcasts/scripts/adb-deploy.sh [ip:port]

# Fast unminified debug build (still epod-signed when keystore is configured)
./reader/scripts/adb-deploy.sh --debug [ip:port]
./podcasts/scripts/adb-deploy.sh --debug [ip:port]
```
- **Target Selection (`adb-common.sh`)**: Bare IPv4 defaults to `:5555` (Wi-Fi / Tailscale `adb connect`). If multiple authorized `adb` devices are attached, scripts fail fast until a target is passed explicitly.
- **Version Code Sync**: `adb-deploy.sh` reads installed `versionCode` via `dumpsys package` and builds with `max(1001, installedVersionCode)` (`vN-local`) so `adb install -r` never hits `INSTALL_FAILED_VERSION_DOWNGRADE` after Obtainium updates.

## 3. On-Device Benchmarking (`perf-check.sh`)
```bash
./reader/scripts/perf-check.sh [iterations] [ip:port]     # default: 5 iterations
./podcasts/scripts/perf-check.sh [iterations] [ip:port]
```
- Measures: (1) cold start `TotalTime` min/median/max + `reportFullyDrawn` logcat line, (2) `dumpsys meminfo` (`Java Heap`, `Native Heap`, `TOTAL PSS`), (3) `dumpsys gfxinfo` frame percentiles/jank, and (4) 10s `/proc/<pid>/stat` CPU %.
- Verify `480 × 800` (`320 × 533 dp`) layouts on larger phones/emulators via in-app **Settings → Dev Settings → Small Screen Preview (`4.3" Real` / `Fit 3:5`)**.

## 4. Obtainium GitHub Releases (`publish-release.sh`)
```bash
./reader/scripts/publish-release.sh [--no-wait] [version]     # triggers release-reader.yml
./podcasts/scripts/publish-release.sh [--no-wait] [version]   # triggers release-podcasts.yml
```
- Tag format: `reader-vN` / `podcasts-vN` (`versionCode = 1000 + N`, asset `epod-<app>-vN.apk`). Omitting `[version]` auto-increments the highest existing release tag by `+1`.
- **CI Wait Gate**: `publish-release.sh` automatically checks `origin/main` for an in-progress app CI run (`reader-ci.yml` / `podcasts-ci.yml`) and waits for it to pass before triggering the release workflow (aborting if CI failed). `release-app-reusable.yml` also waits for any in-progress app CI on the target commit and falls back to `testDebugUnitTest` (not `testReleaseUnitTest`, which fails on debug-only Compose Robolectric manifests) when no CI run exists.
- **Monitoring Releases**: When triggering and monitoring GitHub Actions release workflows, immediately reply to the user with the workflow run URL(s) as soon as they are available before waiting for completion.
- Obtainium config: Source `https://github.com/eddiehu/epod` · Tag regex `<app>-v.*` · APK regex `epod-<app>-.*\.apk` (+ read-only PAT if repo is private).

## 5. Troubleshooting
- `INSTALL_FAILED_UPDATE_INCOMPATIBLE`: Signing key mismatch between installed Obtainium APK and local build—verify `<app>/keystore.properties` matches CI `EPOD_KEYSTORE_*` secrets, or uninstall the prior build first if migrating keys.
- `INSTALL_FAILED_VERSION_DOWNGRADE`: Pass an explicit `-PversionCode` >= device `versionCode`, or use `adb-deploy.sh` (auto-matches installed `versionCode`).
- `Signed APK not found` / `app-release-unsigned.apk`: Configure `<app>/keystore.properties` or `EPOD_KEYSTORE_*` env vars before building `assembleRelease`.
