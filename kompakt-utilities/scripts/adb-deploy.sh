#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$APP_DIR/.." && pwd)"

# shellcheck source=../../scripts/adb-common.sh
source "$REPO_ROOT/scripts/adb-common.sh"

ADB_BIN="$(resolve_adb "$APP_DIR")"
connect_and_select_adb_target "$ADB_BIN" "${1:-}"

# Match any higher installed Obtainium versionCode on device so `adb install -r` never fails with
# INSTALL_FAILED_VERSION_DOWNGRADE while still allowing the next +1 Obtainium release to upgrade cleanly.
INSTALLED_VERSION_CODE="$("$ADB_BIN" "${ADB_ARGS[@]}" shell dumpsys package com.epod.utilities 2>/dev/null \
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

echo "Building kompakt-utilities (versionCode=$TARGET_VERSION_CODE, versionName=$TARGET_VERSION_NAME)..."
"$SCRIPT_DIR/build.sh" --version-code "$TARGET_VERSION_CODE" --version-name "$TARGET_VERSION_NAME"
APK="$APP_DIR/build/utilities.apk"

echo "Installing $APK on ${ADB_TARGET:-default device}..."
"$ADB_BIN" "${ADB_ARGS[@]}" install -r "$APK"

echo "Granting WRITE_SETTINGS, WRITE_SECURE_SETTINGS, and enabling UtilitiesAccessibilityService..."
"$ADB_BIN" "${ADB_ARGS[@]}" shell '
  appops set com.epod.utilities WRITE_SETTINGS allow
  pm grant com.epod.utilities android.permission.WRITE_SECURE_SETTINGS || true
  CUR=$(settings get secure enabled_accessibility_services)
  SVC="com.epod.utilities/com.epod.utilities.UtilitiesAccessibilityService"
  if [ -z "$CUR" ] || [ "$CUR" = "null" ]; then
    NEW="$SVC"
  elif echo "$CUR" | grep -q "$SVC"; then
    NEW="$CUR"
  else
    NEW="$CUR:$SVC"
  fi
  settings put secure enabled_accessibility_services "$NEW"
  settings put secure accessibility_enabled 1
  cmd notification allow_listener com.epod.utilities/com.epod.utilities.UtilitiesNotificationListener || true
  am start -n com.epod.utilities/.MainActivity
'
