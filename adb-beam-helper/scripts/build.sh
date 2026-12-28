#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$APP_DIR/.." && pwd)"
SHARED_BEAM_DIR="$REPO_ROOT/kompakt-utilities/src/com/epod/utilities"

VERSION_CODE=""
VERSION_NAME=""
RELEASE_SIGNING=0
while [ $# -gt 0 ]; do
  case "$1" in
    --version-code)
      [ $# -ge 2 ] || { echo "Error: --version-code requires a value." >&2; exit 1; }
      VERSION_CODE="$2"
      shift 2
      ;;
    --version-name)
      [ $# -ge 2 ] || { echo "Error: --version-name requires a value." >&2; exit 1; }
      VERSION_NAME="$2"
      shift 2
      ;;
    --release-signing)
      RELEASE_SIGNING=1
      shift
      ;;
    -h|--help)
      echo "Usage: ./adb-beam-helper/scripts/build.sh [--version-code <N>] [--version-name <vN>] [--release-signing]"
      exit 0
      ;;
    *)
      echo "Error: Unknown argument: $1" >&2
      exit 1
      ;;
  esac
done

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ] && [ -d "$HOME/Android/Sdk" ]; then
  SDK="$HOME/Android/Sdk"
elif [ -z "$SDK" ] && [ -d "/tmp/android-toolchain/android-sdk" ]; then
  SDK="/tmp/android-toolchain/android-sdk"
fi
if [ -z "$SDK" ] || [ ! -d "$SDK" ]; then
  echo "Error: ANDROID_HOME not found." >&2
  exit 1
fi

BT="$(ls -d "$SDK"/build-tools/35.* "$SDK"/build-tools/34.* 2>/dev/null | sort -V | tail -n 1 || true)"
PLATFORM="$(ls "$SDK"/platforms/android-34/android.jar "$SDK"/platforms/android-35/android.jar 2>/dev/null | head -n 1 || true)"
if [ -z "$BT" ] || [ -z "$PLATFORM" ]; then
  echo "Error: Android build-tools (34+/35+) or android.jar not found in $SDK." >&2
  exit 1
fi

BUILD="$APP_DIR/build"
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/obj" "$BUILD/res-compiled"

MANIFEST="$BUILD/AndroidManifest.xml"
cp "$APP_DIR/AndroidManifest.xml" "$MANIFEST"
if [ -n "$VERSION_CODE" ] || [ -n "$VERSION_NAME" ]; then
  python3 - "$MANIFEST" "$VERSION_CODE" "$VERSION_NAME" <<'PY'
import re, sys
path, vc, vn = sys.argv[1], sys.argv[2], sys.argv[3]
with open(path, "r", encoding="utf-8") as f:
    text = f.read()
if vc:
    text, n = re.subn(r'android:versionCode="[^"]*"', f'android:versionCode="{vc}"', text, count=1)
    if n != 1:
        raise SystemExit("Failed to substitute android:versionCode in AndroidManifest.xml")
if vn:
    text, n = re.subn(r'android:versionName="[^"]*"', f'android:versionName="{vn}"', text, count=1)
    if n != 1:
        raise SystemExit("Failed to substitute android:versionName in AndroidManifest.xml")
with open(path, "w", encoding="utf-8") as f:
    f.write(text)
PY
fi

"$BT/aapt2" compile --dir "$APP_DIR/res" -o "$BUILD/res-compiled/res.zip"
"$BT/aapt2" link \
  -o "$BUILD/unaligned.apk" \
  -I "$PLATFORM" \
  --manifest "$MANIFEST" \
  --java "$BUILD/gen" \
  "$BUILD/res-compiled/res.zip"

javac -source 11 -target 11 \
  -classpath "$PLATFORM" \
  -d "$BUILD/obj" \
  "$BUILD/gen/com/epod/adbbeam/R.java" \
  "$SHARED_BEAM_DIR/WirelessAdbPolicy.java" \
  "$SHARED_BEAM_DIR/AdbBeamPolicy.java" \
  "$SHARED_BEAM_DIR/AdbBeamClient.java" \
  "$APP_DIR"/src/com/epod/adbbeam/*.java

CLASS_FILES=()
while IFS= read -r -d '' f; do
  CLASS_FILES+=("$f")
done < <(find "$BUILD/obj" -name '*.class' -print0)

"$BT/d8" \
  --min-api 30 \
  --lib "$PLATFORM" \
  --output "$BUILD" \
  "${CLASS_FILES[@]}"

(cd "$BUILD" && zip -q -u unaligned.apk classes.dex)
"$BT/zipalign" -f 4 "$BUILD/unaligned.apk" "$BUILD/aligned.apk"

KS_FILE=""
KS_PASS=""
KEY_ALIAS=""
KEY_PASS=""
CONFIGURED_SIGNING=0

KS_PROPS="$APP_DIR/keystore.properties"
if [ ! -f "$KS_PROPS" ] && [ -f "$REPO_ROOT/kompakt-utilities/keystore.properties" ]; then
  KS_PROPS="$REPO_ROOT/kompakt-utilities/keystore.properties"
fi
if [ ! -f "$KS_PROPS" ] && [ -f "$REPO_ROOT/podcasts/keystore.properties" ]; then
  KS_PROPS="$REPO_ROOT/podcasts/keystore.properties"
fi

if [ -f "$KS_PROPS" ]; then
  CONFIGURED_SIGNING=1
  PROPS_DIR="$(cd "$(dirname "$KS_PROPS")" && pwd)"
  RAW_STORE="$(grep -E '^storeFile=' "$KS_PROPS" | head -n 1 | cut -d= -f2- || true)"
  KS_PASS="$(grep -E '^storePassword=' "$KS_PROPS" | head -n 1 | cut -d= -f2- || true)"
  KEY_ALIAS="$(grep -E '^keyAlias=' "$KS_PROPS" | head -n 1 | cut -d= -f2- || true)"
  KEY_PASS="$(grep -E '^keyPassword=' "$KS_PROPS" | head -n 1 | cut -d= -f2- || true)"
  if [ -n "$RAW_STORE" ]; then
    if [[ "$RAW_STORE" = /* ]]; then
      KS_FILE="$RAW_STORE"
    else
      KS_FILE="$PROPS_DIR/$RAW_STORE"
    fi
  fi
elif [ -n "${EPOD_KEYSTORE_FILE:-}" ]; then
  CONFIGURED_SIGNING=1
  KS_FILE="$EPOD_KEYSTORE_FILE"
  KS_PASS="${EPOD_KEYSTORE_PASSWORD:-}"
  KEY_ALIAS="${EPOD_KEY_ALIAS:-}"
  KEY_PASS="${EPOD_KEY_PASSWORD:-}"
fi

if [ "$CONFIGURED_SIGNING" -eq 1 ]; then
  if [ -z "$KS_FILE" ] || [ ! -f "$KS_FILE" ]; then
    echo "Error: Configured keystore file not found: ${KS_FILE:-<empty>}" >&2
    exit 1
  fi
elif [ "$RELEASE_SIGNING" -eq 1 ]; then
  echo "Error: --release-signing requires keystore.properties or EPOD_KEYSTORE_FILE." >&2
  exit 1
else
  DEBUG_KS_DIR="${XDG_CACHE_HOME:-$HOME/.cache}/epod-adb-beam-helper"
  mkdir -p "$DEBUG_KS_DIR"
  KS_FILE="$DEBUG_KS_DIR/debug.jks"
  KS_PASS="adbbeam"
  KEY_ALIAS="adbbeam"
  KEY_PASS="adbbeam"
  if [ ! -f "$KS_FILE" ]; then
    keytool -genkeypair -noprompt \
      -keystore "$KS_FILE" \
      -storepass "$KS_PASS" \
      -keypass "$KEY_PASS" \
      -alias "$KEY_ALIAS" \
      -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=AdbBeam, O=epod, C=US" >/dev/null 2>&1
  fi
fi

OUT_APK="$BUILD/adb-beam-helper.apk"
"$BT/apksigner" sign \
  --ks "$KS_FILE" \
  --ks-pass "pass:$KS_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --ks-key-alias "$KEY_ALIAS" \
  --out "$OUT_APK" \
  "$BUILD/aligned.apk"

"$BT/apksigner" verify "$OUT_APK"
echo "Built: $OUT_APK ($(du -h "$OUT_APK" | cut -f1))"
