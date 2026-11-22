#!/usr/bin/env bash
set -euo pipefail

APP_DIR=""
APP_ID=""
APP_LABEL="App"
USAGE_CMD=""
DEPLOY_HINT=""
CPU_DESC="10-second idle CPU % sample (/proc/<pid>/stat)"
ITERATIONS=5
TARGET=""

usage() {
  cat <<EOF
Usage: ${USAGE_CMD:-./scripts/epod-perf-check.sh} [iterations] [ip:port]

Benchmarks $APP_ID on a connected Android / Mudita Kompakt device:
  1. Cold start latency (am force-stop -> am start -W): min / median / max TotalTime ms
  2. Memory footprint (dumpsys meminfo): TOTAL PSS, Java Heap, Native Heap
  3. Frame rendering & jank (dumpsys gfxinfo): rendered/janky frames + p50/p90/p95/p99 ms
  4. $CPU_DESC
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
    --deploy-hint)
      DEPLOY_HINT="$2"
      shift 2
      ;;
    --cpu-desc)
      CPU_DESC="$2"
      shift 2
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

if [ -z "$APP_DIR" ] || [ -z "$APP_ID" ]; then
  echo "Error: --app-dir and --app-id are required." >&2
  exit 1
fi

if [ "$ITERATIONS" -lt 1 ]; then
  echo "Error: iterations must be >= 1" >&2
  exit 1
fi

MAIN_COMPONENT="$APP_ID/.MainActivity"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=adb-common.sh
source "$SCRIPT_DIR/adb-common.sh"

ADB_BIN="$(resolve_adb "$APP_DIR")" || {
  echo "Error: Could not find adb on PATH, in local.properties sdk.dir, ANDROID_HOME, or /tmp/android-toolchain/android-sdk." >&2
  exit 1
}

connect_and_select_adb_target "$ADB_BIN" "$TARGET"

adb_shell() {
  "$ADB_BIN" "${ADB_ARGS[@]}" shell "$@" | tr -d '\r'
}

if ! adb_shell pm path "$APP_ID" | grep -q "package:"; then
  echo "Error: $APP_ID is not installed on the connected device. Run ${DEPLOY_HINT:-adb-deploy.sh} first." >&2
  exit 1
fi

DEVICE_MODEL="$(adb_shell getprop ro.product.model)"
ANDROID_REL="$(adb_shell getprop ro.build.version.release)"
API_LEVEL="$(adb_shell getprop ro.build.version.sdk)"

echo "============================================================"
echo " $APP_LABEL Performance Check ($APP_ID)"
echo " Device: $DEVICE_MODEL (Android $ANDROID_REL / API $API_LEVEL)"
echo "============================================================"

echo ""
echo "[1/4] Cold Start Benchmark ($ITERATIONS iterations)"
adb_shell logcat -c >/dev/null 2>&1 || true

declare -a START_TIMES=()
for ((i = 1; i <= ITERATIONS; i++)); do
  adb_shell am force-stop "$APP_ID"
  sleep 1
  if [ "$i" -eq "$ITERATIONS" ]; then
    adb_shell dumpsys gfxinfo "$APP_ID" reset >/dev/null 2>&1 || true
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

FULLY_DRAWN_LINE="$(adb_shell "logcat -d -s ActivityTaskManager:I ActivityManager:I 2>/dev/null" | grep -E "FullyDrawn.*$APP_ID" | tail -n1 || true)"
if [ -n "$FULLY_DRAWN_LINE" ]; then
  echo "  -> Last reportFullyDrawn: $FULLY_DRAWN_LINE"
fi

sleep 2

echo ""
echo "[2/4] Memory Footprint (dumpsys meminfo $APP_ID)"
MEM_OUT="$(adb_shell dumpsys meminfo "$APP_ID")"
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
echo "[3/4] Frame Timing & Jank (dumpsys gfxinfo $APP_ID)"
GFX_OUT="$(adb_shell dumpsys gfxinfo "$APP_ID")"
printf '%s\n' "$GFX_OUT" | grep -E "Total frames rendered:|Janky frames:|50th percentile:|90th percentile:|95th percentile:|99th percentile:" | sed 's/^[[:space:]]*/  /' || echo "  (No frame stats recorded yet)"

echo ""
echo "[4/4] 10-Second Process CPU Sample"
PID="$(adb_shell pidof "$APP_ID" | awk '{print $1}')"
if [ -z "$PID" ]; then
  echo "  Process not running."
elif ! [[ "$PID" =~ ^[0-9]+$ ]]; then
  echo "  Unexpected pidof output: $PID" >&2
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

    awk -v pid="$PID" -v p1="$PROC_TICKS_1" -v p2="$PROC_TICKS_2" -v s1="$SYS_TICKS_1" -v s2="$SYS_TICKS_2" -v hz="$CLK_TCK" '
      BEGIN {
        dp = (p2 - p1 > 0) ? (p2 - p1) : 0
        ds = (s2 - s1 > 0) ? (s2 - s1) : 1
        cpu_ms = (dp * 1000.0) / hz
        core_pct = (dp / (hz * 10.0)) * 100.0
        soc_pct = (dp / ds) * 100.0
        printf "  PID %s over 10.0s: %.0f ms CPU time | %.2f%% of 1 core | %.2f%% total SoC\n", pid, cpu_ms, core_pct, soc_pct
      }
    '
  else
    adb_shell top -n 1 -b | grep "$APP_ID" | head -n 3 | sed 's/^/  /' || true
  fi
fi

echo ""
echo "Done."
