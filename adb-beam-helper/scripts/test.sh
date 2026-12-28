#!/usr/bin/env bash
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
REPO_ROOT="$(cd "$APP_DIR/.." && pwd)"
SHARED_BEAM_DIR="$REPO_ROOT/kompakt-utilities/src/com/epod/utilities"
SRC_DIR="$APP_DIR/src/com/epod/adbbeam"
TEST_DIR="$APP_DIR/test/com/epod/adbbeam"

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

echo "Compiling pure-Java adb-beam-helper classes & tests..."
javac -source 11 -target 11 -d "$OUT_DIR" \
  "$SHARED_BEAM_DIR/WirelessAdbPolicy.java" \
  "$SHARED_BEAM_DIR/AdbBeamPolicy.java" \
  "$SHARED_BEAM_DIR/AdbBeamClient.java" \
  "$SRC_DIR/BeamRunPolicy.java" \
  "$TEST_DIR"/*.java

echo "Running BeamRunPolicyTest..."
java -cp "$OUT_DIR" com.epod.adbbeam.BeamRunPolicyTest
