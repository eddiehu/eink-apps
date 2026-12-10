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
- **Pre-Release CI Gate (Prevent Failure Emails)**:
  - Before dispatching, confirm the target app has unreleased changes since its latest `reader-v*` / `podcasts-v*` tag and verify its latest `main` CI run (`reader-ci.yml` / `podcasts-ci.yml`) is green.
  - Never pass `--no-wait` unless the user explicitly asks to bypass CI. `epod-publish-release.sh` checks `main`'s tip SHA first and falls back to the latest `push` CI run on `branch=main` (covering path-filtered commits when unrelated changes sit on top); `release-app-reusable.yml` resolves the latest commit touching `<app_dir>`, `core-eink`, `core-common`, or `.github/workflows/<ci_workflow>` via `git log -n 1`, waits for in-progress CI, refuses to publish on `failure`/`timed_out`/`cancelled`, and falls back to `testDebugUnitTest` (never `testReleaseUnitTest`) only when no CI run exists for that commit.
  - If an app's latest CI run on `main` is red, **do not dispatch the release**—diagnose and fix CI on a branch, merge/push to `main`, and let `publish-release.sh` wait for the new CI run to pass before dispatching. If you just pushed to `main`, wait briefly for GitHub Actions to register the new CI run before invoking `publish-release.sh`.
- **Monitor to Completion & Auto-Fix Failures**:
  - Immediately share the dispatched `release-<app>.yml` run URL(s) with the user as soon as they are returned.
  - Always monitor every dispatched release workflow until it finishes via `gh run watch <run-id> --exit-status` (run asynchronously with `NotificationTimeoutSeconds`; do not stop at dispatch).
  - On success, confirm the published release tag (`gh release list --limit 5`) and report the final version to the user.
  - On failure, inspect `gh run view <run-id> --log-failed`, diagnose and fix the root cause on a branch, verify locally (`./scripts/verify.sh ...`), merge and push to `main`, wait for app CI to go green, and re-run `./<app>/scripts/publish-release.sh` + monitor the new release run until it succeeds.
- Obtainium config: Source `https://github.com/eddiehu/epod` · Tag regex `<app>-v.*` · APK regex `epod-<app>-.*\.apk` (+ read-only PAT if repo is private).

## 5. Troubleshooting
- `INSTALL_FAILED_UPDATE_INCOMPATIBLE`: Signing key mismatch between installed Obtainium APK and local build—verify `<app>/keystore.properties` matches CI `EPOD_KEYSTORE_*` secrets, or uninstall the prior build first if migrating keys.
- `INSTALL_FAILED_VERSION_DOWNGRADE`: Pass an explicit `-PversionCode` >= device `versionCode`, or use `adb-deploy.sh` (auto-matches installed `versionCode`).
- `Signed APK not found` / `app-release-unsigned.apk`: Configure `<app>/keystore.properties` or `EPOD_KEYSTORE_*` env vars before building `assembleRelease`.
