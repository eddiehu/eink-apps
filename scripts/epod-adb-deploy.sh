#!/usr/bin/env bash
set -euo pipefail

APP_DIR=""
APP_ID=""
APP_LABEL=""
USAGE_CMD=""
BUILD_TYPE="release"
TARGET=""

usage() {
  cat <<EOF
Usage: ${USAGE_CMD:-./scripts/epod-adb-deploy.sh} [--debug] [ip:port]

Builds the signed APK (release by default, or debug with --debug), installs it
over adb (optionally connecting to [ip:port] first), and launches MainActivity.
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --app-dir)
      APP_DIR="$2"
      shift 2
      ;;
    --app-id)
      APP_ID="$2"
      shift 2
      ;;
    --app-label)
      APP_LABEL="$2"
      shift 2
      ;;
    --usage-cmd)
      USAGE_CMD="$2"
      shift 2
      ;;
    --debug)
      BUILD_TYPE="debug"
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      echo "Unknown option: $1" >&2
      usage >&2
      exit 1
      ;;
    *)
      if [ -n "$TARGET" ]; then
        echo "Unexpected extra argument: $1" >&2
        usage >&2
        exit 1
      fi
      TARGET="$1"
      shift
      ;;
  esac
done

if [ -z "$APP_DIR" ] || [ -z "$APP_ID" ]; then
  echo "Error: --app-dir and --app-id are required." >&2
  exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=adb-common.sh
source "$SCRIPT_DIR/adb-common.sh"

if ! command -v java >/dev/null 2>&1; then
  if [ -d "/home/deck/.local/jdks/temurin-21" ]; then
    export JAVA_HOME="/home/deck/.local/jdks/temurin-21"
    export PATH="$JAVA_HOME/bin:$PATH"
  elif [ -O "/tmp/android-toolchain/jdk17" ] && [ -d "/tmp/android-toolchain/jdk17" ]; then
    export JAVA_HOME="/tmp/android-toolchain/jdk17"
    export PATH="$JAVA_HOME/bin:$PATH"
  else
    echo "Error: java not found on PATH, /home/deck/.local/jdks/temurin-21, or /tmp/android-toolchain/jdk17." >&2
    exit 1
  fi
fi

ADB_BIN="$(resolve_adb "$APP_DIR")" || {
  echo "Error: Could not find adb on PATH, in local.properties sdk.dir, ANDROID_HOME, or /tmp/android-toolchain/android-sdk." >&2
  exit 1
}

if [ "$BUILD_TYPE" = "debug" ]; then
  GRADLE_TASK="assembleDebug"
  APK_PATH="$APP_DIR/app/build/outputs/apk/debug/app-debug.apk"
else
  GRADLE_TASK="assembleRelease"
  APK_PATH="$APP_DIR/app/build/outputs/apk/release/app-release.apk"
fi

connect_and_select_adb_target "$ADB_BIN" "$TARGET"

# Match any higher installed Obtainium versionCode on device so `adb install -r` never fails with
# INSTALL_FAILED_VERSION_DOWNGRADE while still allowing the next +1 Obtainium release to upgrade cleanly.
INSTALLED_VERSION_CODE="$("$ADB_BIN" "${ADB_ARGS[@]}" shell dumpsys package "$APP_ID" 2>/dev/null \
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

echo "Building $GRADLE_TASK (versionCode=$TARGET_VERSION_CODE, versionName=$TARGET_VERSION_NAME) in $APP_DIR..."
(cd "$APP_DIR" && ./gradlew "$GRADLE_TASK" -PversionCode="$TARGET_VERSION_CODE" -PversionName="$TARGET_VERSION_NAME")

if [ ! -f "$APK_PATH" ]; then
  echo "Error: Signed APK not found at $APK_PATH" >&2
  if [ "$BUILD_TYPE" = "release" ] && [ -f "$APP_DIR/app/build/outputs/apk/release/app-release-unsigned.apk" ]; then
    echo "Hint: Only app-release-unsigned.apk was generated. Ensure ${APP_LABEL:-app} keystore.properties or EPOD_KEYSTORE_* env vars are configured." >&2
  fi
  exit 1
fi

echo "Installing $APK_PATH..."
"$ADB_BIN" "${ADB_ARGS[@]}" install -r "$APK_PATH"

echo "Launching $APP_ID/.MainActivity..."
"$ADB_BIN" "${ADB_ARGS[@]}" shell am start -n "$APP_ID/.MainActivity"
