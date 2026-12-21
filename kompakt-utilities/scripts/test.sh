#!/usr/bin/env bash
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
SRC_DIR="$APP_DIR/src/com/epod/utilities"
TEST_DIR="$APP_DIR/test/com/epod/utilities"

# Auto-configure JAVA_HOME if not already exported
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "${JAVA_HOME}/bin/java" ]; then
  if [ -d "/home/deck/.local/jdks/temurin-21" ] && [ -x "/home/deck/.local/jdks/temurin-21/bin/java" ]; then
    export JAVA_HOME="/home/deck/.local/jdks/temurin-21"
  elif [ -O "/tmp/android-toolchain/jdk17" ] && [ -x "/tmp/android-toolchain/jdk17/bin/java" ]; then
    export JAVA_HOME="/tmp/android-toolchain/jdk17"
  fi
fi
if [ -n "${JAVA_HOME:-}" ] && [ -d "${JAVA_HOME}/bin" ]; then
  export PATH="${JAVA_HOME}/bin:${PATH}"
fi

OUT_DIR="$(mktemp -d)"
trap 'rm -rf "$OUT_DIR"' EXIT

echo "Compiling pure-Java kompakt-utilities classes & tests..."
javac -source 11 -target 11 -d "$OUT_DIR" \
  "$SRC_DIR/BrightnessScale.java" \
  "$SRC_DIR/FileTransferServer.java" \
  "$SRC_DIR/FileTransferWebSpa.java" \
  "$SRC_DIR/HttpCodecAndJson.java" \
  "$SRC_DIR/HttpSecurityGuards.java" \
  "$SRC_DIR/PinSessionAuth.java" \
  "$SRC_DIR/QrEncoder.java" \
  "$SRC_DIR/NotificationLogStore.java" \
  "$SRC_DIR/WifiSleepPolicy.java" \
  "$SRC_DIR/AccessibilityBackKeyPolicy.java" \
  "$SRC_DIR/WirelessAdbPolicy.java" \
  "$SRC_DIR/AdbBeamPolicy.java" \
  "$SRC_DIR/AdbBeamClient.java" \
  "$TEST_DIR"/*.java

for test_class in BrightnessScaleTest FileTransferCoreTest NotificationLogStoreTest ServicePolicyTest WirelessAdbPolicyTest AdbBeamTest; do
  echo "Running $test_class..."
  java -cp "$OUT_DIR" "com.epod.utilities.$test_class"
done
