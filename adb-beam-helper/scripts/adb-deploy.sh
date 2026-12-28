#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$APP_DIR/.." && pwd)"

# shellcheck source=../../scripts/adb-common.sh
source "$REPO_ROOT/scripts/adb-common.sh"

ADB_BIN="$(resolve_adb "$APP_DIR")"
connect_and_select_adb_target "$ADB_BIN" "${1:-}"

INSTALLED_VERSION_CODE="$("$ADB_BIN" "${ADB_ARGS[@]}" shell dumpsys package com.epod.adbbeam 2>/dev/null \
  | sed -n 's/.*versionCode=\([0-9][0-9]*\).*/\1/p' \
  | head -n1 || true)"

TARGET_VERSION_CODE=1001
if [[ "${INSTALLED_VERSION_CODE:-}" =~ ^[0-9]+$ ]] && [ "$INSTALLED_VERSION_CODE" -gt "$TARGET_VERSION_CODE" ]; then
  TARGET_VERSION_CODE="$INSTALLED_VERSION_CODE"
fi
if [ "$TARGET_VERSION_CODE" -gt 1000 ]; then
  TARGET_VERSION_NAME="v$((TARGET_VERSION_CODE - 1000))-local"
else
  TARGET_VERSION_NAME="v1-local"
fi

echo "Building adb-beam-helper (versionCode=$TARGET_VERSION_CODE, versionName=$TARGET_VERSION_NAME)..."
"$SCRIPT_DIR/build.sh" --version-code "$TARGET_VERSION_CODE" --version-name "$TARGET_VERSION_NAME"
APK="$APP_DIR/build/adb-beam-helper.apk"

echo "Installing $APK on ${ADB_TARGET:-default device}..."
"$ADB_BIN" "${ADB_ARGS[@]}" install -r "$APK"

echo "Launching ADB Beam once to clear Android stopped state..."
"$ADB_BIN" "${ADB_ARGS[@]}" shell am start -n com.epod.adbbeam/.MainActivity
