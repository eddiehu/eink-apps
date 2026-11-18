#!/usr/bin/env bash

resolve_adb() {
  local podcasts_dir="$1"

  if command -v adb >/dev/null 2>&1; then
    command -v adb
    return 0
  fi

  local local_props="$podcasts_dir/local.properties"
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

  local tmp_adb="/tmp/android-toolchain/android-sdk/platform-tools/adb"
  if [ -O "$tmp_adb" ] && [ -x "$tmp_adb" ]; then
    echo "$tmp_adb"
    return 0
  fi

  return 1
}

# Connects to an optional explicit target (normalizing bare IPv4 to :5555), validates authorization,
# and exports ADB_TARGET and ADB_ARGS=(-s "$target") without falling back to unintended devices.
connect_and_select_adb_target() {
  local adb_bin="$1"
  local raw_target="${2:-}"
  local target="$raw_target"

  ADB_TARGET=""
  ADB_ARGS=()

  if [ -n "$target" ]; then
    if [[ "$target" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
      target="$target:5555"
    fi
    if [[ "$target" == *:* ]]; then
      echo "Connecting to $target..."
      "$adb_bin" connect "$target" >/dev/null
    fi
    if ! "$adb_bin" devices | awk -v target="$target" 'NR > 1 && $1 == target && $2 == "device" { found=1 } END { exit !found }'; then
      echo "Error: Target adb device '$target' is not connected and authorized." >&2
      "$adb_bin" devices >&2
      exit 1
    fi
    ADB_TARGET="$target"
    ADB_ARGS=(-s "$target")
    return 0
  fi

  local connected_count
  connected_count="$("$adb_bin" devices | awk 'NR > 1 && $2 == "device" { count++ } END { print count + 0 }')"
  if [ "$connected_count" -eq 0 ]; then
    echo "Error: No authorized adb device connected." >&2
    "$adb_bin" devices >&2
    exit 1
  fi
  if [ "$connected_count" -gt 1 ]; then
    echo "Error: Multiple authorized adb devices connected; pass target device explicitly." >&2
    "$adb_bin" devices >&2
    exit 1
  fi
}
