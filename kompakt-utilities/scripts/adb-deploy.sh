#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$APP_DIR/.." && pwd)"

# shellcheck source=../../scripts/adb-common.sh
source "$REPO_ROOT/scripts/adb-common.sh"

ADB_BIN="$(resolve_adb "$APP_DIR")"
connect_and_select_adb_target "$ADB_BIN" "${1:-}"

"$SCRIPT_DIR/build.sh"
APK="$APP_DIR/build/utilities.apk"

echo "Installing $APK on ${ADB_TARGET:-default device}..."
"$ADB_BIN" "${ADB_ARGS[@]}" install -r "$APK"

echo "Granting WRITE_SETTINGS and enabling UtilitiesAccessibilityService..."
"$ADB_BIN" "${ADB_ARGS[@]}" shell '
  appops set com.epod.utilities WRITE_SETTINGS allow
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
