#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$APP_DIR/.." && pwd)"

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

"$BT/aapt2" compile --dir "$APP_DIR/res" -o "$BUILD/res-compiled/res.zip"
"$BT/aapt2" link \
  -o "$BUILD/unaligned.apk" \
  -I "$PLATFORM" \
  --manifest "$APP_DIR/AndroidManifest.xml" \
  --java "$BUILD/gen" \
  "$BUILD/res-compiled/res.zip"

javac -source 11 -target 11 \
  -classpath "$PLATFORM" \
  -d "$BUILD/obj" \
  "$BUILD/gen/com/epod/utilities/R.java" \
  "$APP_DIR"/src/com/epod/utilities/*.java

"$BT/d8" \
  --min-api 28 \
  --lib "$PLATFORM" \
  --output "$BUILD" \
  "$BUILD"/obj/com/epod/utilities/*.class

(cd "$BUILD" && zip -q -u unaligned.apk classes.dex)
"$BT/zipalign" -f 4 "$BUILD/unaligned.apk" "$BUILD/aligned.apk"

# Signing: utilities/keystore.properties -> EPOD_KEYSTORE_* -> local debug fallback
KS_FILE=""
KS_PASS=""
KEY_ALIAS=""
KEY_PASS=""

KS_PROPS="$APP_DIR/keystore.properties"
if [ ! -f "$KS_PROPS" ] && [ -f "$REPO_ROOT/podcasts/keystore.properties" ]; then
  KS_PROPS="$REPO_ROOT/podcasts/keystore.properties"
fi

if [ -f "$KS_PROPS" ]; then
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
  KS_FILE="$EPOD_KEYSTORE_FILE"
  KS_PASS="${EPOD_KEYSTORE_PASSWORD:-}"
  KEY_ALIAS="${EPOD_KEY_ALIAS:-}"
  KEY_PASS="${EPOD_KEY_PASSWORD:-}"
fi

if [ -z "$KS_FILE" ] || [ ! -f "$KS_FILE" ]; then
  KS_FILE="$BUILD/debug.jks"
  KS_PASS="utilities"
  KEY_ALIAS="utilities"
  KEY_PASS="utilities"
  keytool -genkeypair -noprompt \
    -keystore "$KS_FILE" \
    -storepass "$KS_PASS" \
    -keypass "$KEY_PASS" \
    -alias "$KEY_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Utilities, O=epod, C=US" >/dev/null 2>&1
fi

OUT_APK="$BUILD/utilities.apk"
"$BT/apksigner" sign \
  --ks "$KS_FILE" \
  --ks-pass "pass:$KS_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --ks-key-alias "$KEY_ALIAS" \
  --out "$OUT_APK" \
  "$BUILD/aligned.apk"

"$BT/apksigner" verify "$OUT_APK"
echo "Built: $OUT_APK ($(du -h "$OUT_APK" | cut -f1))"
