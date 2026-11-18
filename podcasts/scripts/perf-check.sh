#!/usr/bin/env bash
set -euo pipefail

usage() {
  cat <<'EOF'
Usage: ./podcasts/scripts/perf-check.sh [iterations] [ip:port]

Benchmarks com.epod.podcasts on a connected Android / Mudita Kompakt device:
  1. Cold start latency (am force-stop -> am start -W): min / median / max TotalTime ms
  2. Memory footprint (dumpsys meminfo): TOTAL PSS, Java Heap, Native Heap
  3. Frame rendering & jank (dumpsys gfxinfo): rendered/janky frames + p50/p90/p95/p99 ms
  4. 10-second idle / background playback CPU % sample (/proc/<pid>/stat)
EOF
}

APP_PKG="com.epod.podcasts"
MAIN_COMPONENT="com.epod.podcasts/.MainActivity"
ITERATIONS=5
TARGET=""

while [ $# -gt 0 ]; do
  case "$1" in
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
      if [[ "$1" =~ ^[0-9]+$ ]] && [ "$ITERATIONS" -eq 5 ] && [ -z "$TARGET" ]; then
        ITERATIONS="$1"
      elif [ -z "$TARGET" ]; then
        TARGET="$1"
      else
        echo "Unexpected extra argument: $1" >&2
        usage >&2
        exit 1
      fi
      shift
      ;;
  esac
done

if [ "$ITERATIONS" -lt 1 ]; then
  echo "Error: iterations must be >= 1" >&2
  exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PODCASTS_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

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

if [ -n "$TARGET" ]; then
  echo "Connecting to $TARGET..."
  "$ADB_BIN" connect "$TARGET" >/dev/null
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

adb_shell() {
  "$ADB_BIN" "${ADB_ARGS[@]}" shell "$@" | tr -d '\r'
}

if ! adb_shell pm path "$APP_PKG" | grep -q "package:"; then
  echo "Error: $APP_PKG is not installed on the connected device. Run ./podcasts/scripts/adb-deploy.sh first." >&2
  exit 1
fi

DEVICE_MODEL="$(adb_shell getprop ro.product.model)"
ANDROID_REL="$(adb_shell getprop ro.build.version.release)"
API_LEVEL="$(adb_shell getprop ro.build.version.sdk)"

echo "============================================================"
echo " Podcasts Performance Check ($APP_PKG)"
echo " Device: $DEVICE_MODEL (Android $ANDROID_REL / API $API_LEVEL)"
echo "============================================================"

echo ""
echo "[1/4] Cold Start Benchmark ($ITERATIONS iterations)"
adb_shell logcat -c >/dev/null 2>&1 || true

declare -a START_TIMES=()
for ((i = 1; i <= ITERATIONS; i++)); do
  adb_shell am force-stop "$APP_PKG"
  sleep 1
  if [ "$i" -eq "$ITERATIONS" ]; then
    adb_shell dumpsys gfxinfo "$APP_PKG" reset >/dev/null 2>&1 || true
  fi
  OUT="$(adb_shell am start -W -n "$MAIN_COMPONENT")"
  TIME_MS="$(printf '%s\n' "$OUT" | awk -F': *' '/^TotalTime:/ { print $2; exit }')"
  if [ -z "$TIME_MS" ]; then
    TIME_MS="$(printf '%s\n' "$OUT" | awk -F': *' '/^WaitTime:/ { print $2; exit }')"
  fi
  TIME_MS="${TIME_MS:-0}"
  START_TIMES+=("$TIME_MS")
  printf "  Run %d/%d: %s ms\n" "$i" "$ITERATIONS" "$TIME_MS"
done

SORTED_TIMES=($(printf '%s\n' "${START_TIMES[@]}" | sort -n))
MIN_MS="${SORTED_TIMES[0]}"
MAX_MS="${SORTED_TIMES[$((ITERATIONS - 1))]}"
MID_IDX=$((ITERATIONS / 2))
if [ $((ITERATIONS % 2)) -eq 1 ]; then
  MEDIAN_MS="${SORTED_TIMES[$MID_IDX]}"
else
  MEDIAN_MS=$(( (SORTED_TIMES[MID_IDX - 1] + SORTED_TIMES[MID_IDX]) / 2 ))
fi
echo "  -> Cold Start TotalTime: min=${MIN_MS} ms | median=${MEDIAN_MS} ms | max=${MAX_MS} ms"

FULLY_DRAWN_LINE="$(adb_shell "logcat -d -s ActivityTaskManager:I ActivityManager:I 2>/dev/null" | grep -E "FullyDrawn.*$APP_PKG" | tail -n1 || true)"
if [ -n "$FULLY_DRAWN_LINE" ]; then
  echo "  -> Last reportFullyDrawn: $FULLY_DRAWN_LINE"
fi

sleep 2

echo ""
echo "[2/4] Memory Footprint (dumpsys meminfo $APP_PKG)"
MEM_OUT="$(adb_shell dumpsys meminfo "$APP_PKG")"
printf '%s\n' "$MEM_OUT" | awk '
  /Java Heap:/   { printf "  %-18s %s KB (%.1f MB)\n", "Java Heap:", $3, $3 / 1024.0 }
  /Native Heap:/ { printf "  %-18s %s KB (%.1f MB)\n", "Native Heap:", $3, $3 / 1024.0 }
  /Graphics:/    { printf "  %-18s %s KB (%.1f MB)\n", "Graphics:", $2, $2 / 1024.0 }
  /Code:/        { printf "  %-18s %s KB (%.1f MB)\n", "Code:", $2, $2 / 1024.0 }
  /TOTAL PSS:/   { printf "  %-18s %s KB (%.1f MB)\n", "TOTAL PSS:", $3, $3 / 1024.0; found_pss=1 }
  /^[[:space:]]*TOTAL[[:space:]]+[0-9]+/ && !found_pss {
    printf "  %-18s %s KB (%.1f MB)\n", "TOTAL PSS:", $2, $2 / 1024.0
    found_pss=1
  }
'

echo ""
echo "[3/4] Frame Timing & Jank (dumpsys gfxinfo $APP_PKG)"
GFX_OUT="$(adb_shell dumpsys gfxinfo "$APP_PKG")"
printf '%s\n' "$GFX_OUT" | grep -E "Total frames rendered:|Janky frames:|50th percentile:|90th percentile:|95th percentile:|99th percentile:" | sed 's/^[[:space:]]*/  /' || echo "  (No frame stats recorded yet)"

echo ""
echo "[4/4] 10-Second Process CPU Sample"
PID="$(adb_shell pidof "$APP_PKG" | awk '{print $1}')"
if [ -z "$PID" ]; then
  echo "  Process not running."
else
  CLK_TCK="$(adb_shell getconf CLK_TCK 2>/dev/null || echo 100)"
  CLK_TCK="${CLK_TCK:-100}"
  STAT_START="$(adb_shell "cat /proc/$PID/stat 2>/dev/null" || true)"
  SYS_START="$(adb_shell "head -n1 /proc/stat 2>/dev/null" || true)"
  sleep 10
  STAT_END="$(adb_shell "cat /proc/$PID/stat 2>/dev/null" || true)"
  SYS_END="$(adb_shell "head -n1 /proc/stat 2>/dev/null" || true)"

  if [ -n "$STAT_START" ] && [ -n "$STAT_END" ]; then
    PROC_TICKS_1="$(printf '%s\n' "$STAT_START" | sed 's/^.*)[[:space:]]*//' | awk '{print $12 + $13}')"
    PROC_TICKS_2="$(printf '%s\n' "$STAT_END" | sed 's/^.*)[[:space:]]*//' | awk '{print $12 + $13}')"
    SYS_TICKS_1="$(printf '%s\n' "$SYS_START" | awk '{sum=0; for (i=2; i<=NF; i++) sum+=$i; print sum}')"
    SYS_TICKS_2="$(printf '%s\n' "$SYS_END" | awk '{sum=0; for (i=2; i<=NF; i++) sum+=$i; print sum}')"

    awk -v p1="$PROC_TICKS_1" -v p2="$PROC_TICKS_2" -v s1="$SYS_TICKS_1" -v s2="$SYS_TICKS_2" -v hz="$CLK_TCK" '
      BEGIN {
        dp = (p2 - p1 > 0) ? (p2 - p1) : 0
        ds = (s2 - s1 > 0) ? (s2 - s1) : 1
        cpu_ms = (dp * 1000.0) / hz
        core_pct = (dp / (hz * 10.0)) * 100.0
        soc_pct = (dp / ds) * 100.0
        printf "  PID %s over 10.0s: %.0f ms CPU time | %.2f%% of 1 core | %.2f%% total SoC\n", "'"$PID"'", cpu_ms, core_pct, soc_pct
      }
    '
  else
    adb_shell top -n 1 -b | grep "$APP_PKG" | head -n 3 | sed 's/^/  /' || true
  fi
fi

echo ""
echo "Done."
