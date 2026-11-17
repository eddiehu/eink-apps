#!/usr/bin/env bash
set -euo pipefail

usage() {
  cat <<'EOF'
Usage: ./podcasts/scripts/adb-deploy.sh [--debug] [ip:port]

Builds the signed APK (release by default, or debug with --debug), installs it
over adb (optionally connecting to [ip:port] first), and launches MainActivity.
EOF
}

BUILD_TYPE="release"
TARGET=""

while [ $# -gt 0 ]; do
  case "$1" in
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

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PODCASTS_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

if ! command -v java >/dev/null 2>&1; then
  if [ -d "/tmp/android-toolchain/jdk17" ]; then
    export JAVA_HOME="/tmp/android-toolchain/jdk17"
    export PATH="$JAVA_HOME/bin:$PATH"
  else
    echo "Error: java not found on PATH and /tmp/android-toolchain/jdk17 does not exist." >&2
    exit 1
  fi
fi

resolve_adb() {
  if command -v adb >/dev/null 2>&1; then
    command -v adb
    return 0
  fi

  local local_props="$PODCASTS_DIR/local.properties"
  if [ -f "$local_props" ]; then
    local sdk_dir
    sdk_dir="$(grep -E '^sdk\.dir=' "$local_props" | head -n1 | cut -d'=' -f2- | tr -d '\r')"
    if [ -n "$sdk_dir" ] && [ -x "$sdk_dir/platform-tools/adb" ]; then
      echo "$sdk_dir/platform-tools/adb"
      return 0
    fi
  fi

  if [ -n "${ANDROID_HOME:-}" ] && [ -x "$ANDROID_HOME/platform-tools/adb" ]; then
    echo "$ANDROID_HOME/platform-tools/adb"
    return 0
  fi

  if [ -n "${ANDROID_SDK_ROOT:-}" ] && [ -x "$ANDROID_SDK_ROOT/platform-tools/adb" ]; then
    echo "$ANDROID_SDK_ROOT/platform-tools/adb"
    return 0
  fi

  if [ -x "/tmp/android-toolchain/android-sdk/platform-tools/adb" ]; then
    echo "/tmp/android-toolchain/android-sdk/platform-tools/adb"
    return 0
  fi

  return 1
}

ADB_BIN="$(resolve_adb)" || {
  echo "Error: Could not find adb on PATH, in local.properties sdk.dir, ANDROID_HOME, or /tmp/android-toolchain/android-sdk." >&2
  exit 1
}

if [ "$BUILD_TYPE" = "debug" ]; then
  GRADLE_TASK="assembleDebug"
  APK_PATH="$PODCASTS_DIR/app/build/outputs/apk/debug/app-debug.apk"
else
  GRADLE_TASK="assembleRelease"
  APK_PATH="$PODCASTS_DIR/app/build/outputs/apk/release/app-release.apk"
fi

echo "Building $GRADLE_TASK in $PODCASTS_DIR..."
(cd "$PODCASTS_DIR" && ./gradlew "$GRADLE_TASK")

if [ ! -f "$APK_PATH" ]; then
  echo "Error: Signed APK not found at $APK_PATH" >&2
  if [ "$BUILD_TYPE" = "release" ] && [ -f "$PODCASTS_DIR/app/build/outputs/apk/release/app-release-unsigned.apk" ]; then
    echo "Hint: Only app-release-unsigned.apk was generated. Ensure podcasts/keystore.properties or EPOD_KEYSTORE_* env vars are configured." >&2
  fi
  exit 1
fi

if [ -n "$TARGET" ]; then
  echo "Connecting to $TARGET..."
  "$ADB_BIN" connect "$TARGET"
fi

CONNECTED_COUNT="$("$ADB_BIN" devices | awk 'NR > 1 && $2 == "device" { count++ } END { print count + 0 }')"
if [ "$CONNECTED_COUNT" -eq 0 ]; then
  echo "Error: No authorized adb device connected." >&2
  "$ADB_BIN" devices >&2
  exit 1
fi

ADB_ARGS=()
if [ -n "$TARGET" ] && "$ADB_BIN" devices | awk -v target="$TARGET" 'NR > 1 && $1 == target && $2 == "device" { found=1 } END { exit !found }'; then
  ADB_ARGS=(-s "$TARGET")
fi

echo "Installing $APK_PATH..."
"$ADB_BIN" "${ADB_ARGS[@]}" install -r "$APK_PATH"

echo "Launching com.epod.podcasts/.MainActivity..."
"$ADB_BIN" "${ADB_ARGS[@]}" shell am start -n com.epod.podcasts/.MainActivity
