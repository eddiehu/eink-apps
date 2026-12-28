#!/usr/bin/env bash

resolve_adb() {
  local app_dir="$1"

  if command -v adb >/dev/null 2>&1; then
    command -v adb
    return 0
  fi

  local local_props="$app_dir/local.properties"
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

  local home_adb="$HOME/Android/Sdk/platform-tools/adb"
  if [ -x "$home_adb" ]; then
    echo "$home_adb"
    return 0
  fi

  local tmp_adb="/tmp/android-toolchain/android-sdk/platform-tools/adb"
  if [ -O "$tmp_adb" ] && [ -x "$tmp_adb" ]; then
    echo "$tmp_adb"
    return 0
  fi

  return 1
}

_is_valid_tailscale_endpoint() {
  local ep="$1"
  if [[ ! "$ep" =~ ^100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.[0-9]{1,3}\.[0-9]{1,3}:[0-9]{1,5}$ ]]; then
    return 1
  fi
  local ip_part="${ep%:*}"
  local port_part="${ep#*:}"
  if [ "${#port_part}" -gt 1 ] && [[ "$port_part" == 0* ]]; then
    return 1
  fi
  if [ "$port_part" -lt 1 ] || [ "$port_part" -gt 65535 ]; then
    return 1
  fi
  local IFS='.'
  read -r o1 o2 o3 o4 <<< "$ip_part"
  for oct in "$o1" "$o2" "$o3" "$o4"; do
    if [ "${#oct}" -gt 1 ] && [[ "$oct" == 0* ]]; then
      return 1
    fi
    if [ "$oct" -gt 255 ]; then
      return 1
    fi
  done
  return 0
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
    local cache_file="${XDG_CACHE_HOME:-$HOME/.cache}/epod-kompakt/adb-endpoint"
    local beamed_unreachable=""
    if [ -f "$cache_file" ] && [ -O "$cache_file" ] && [ ! -L "$cache_file" ]; then
      local cached_target=""
      IFS= read -r cached_target < "$cache_file" || true
      cached_target="${cached_target%$'\r'}"
      if _is_valid_tailscale_endpoint "$cached_target"; then
        echo "Connecting to beamed Kompakt endpoint $cached_target..."
        "$adb_bin" connect "$cached_target" >/dev/null || true
        if "$adb_bin" devices | awk -v target="$cached_target" 'NR > 1 && $1 == target && $2 == "device" { found=1 } END { exit !found }'; then
          ADB_TARGET="$cached_target"
          ADB_ARGS=(-s "$cached_target")
          return 0
        fi
        beamed_unreachable="$cached_target"
      fi
    fi
    if [ -n "$beamed_unreachable" ]; then
      echo "Error: No authorized adb device connected (cached beamed endpoint '$beamed_unreachable' was unreachable)." >&2
    else
      echo "Error: No authorized adb device connected." >&2
    fi
    "$adb_bin" devices >&2
    exit 1
  fi
  if [ "$connected_count" -gt 1 ]; then
    echo "Error: Multiple authorized adb devices connected; pass target device explicitly." >&2
    "$adb_bin" devices >&2
    exit 1
  fi
}
