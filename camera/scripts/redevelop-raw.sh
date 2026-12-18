#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$APP_DIR/.." && pwd)"

usage() {
  cat <<'EOF'
Usage: ./camera/scripts/redevelop-raw.sh <input-dir> [output-dir] [options]

Develops archived .i420 + .json raw captures locally on JVM using CpuFilmDevelopEngine.

Options:
  --pull [adb-serial]         Pull /sdcard/Android/data/com.epod.camera/files/raw_captures/.
                              into <input-dir> via adb before developing
  --stocks <csv>              Comma-separated stocks (default: neutral,gold200,classic_chrome,proccd,trix400)
  --grain <level>             Override grain: off|subtle|normal|strong
  --tonemap-log <mode>        Override log curve: auto|true|false (default: auto)
  --luts-dir <dir>            Directory containing luts/*.cube (default: camera/app/src/main/assets)
  -h, --help                  Show this help
EOF
}

if [ $# -lt 1 ]; then
  usage >&2
  exit 1
fi

PULL=0
ADB_SERIAL=""
STOCKS=""
GRAIN=""
TONEMAP_LOG=""
LUTS_DIR="${APP_DIR}/app/src/main/assets"
POSITIONAL=()

while [ $# -gt 0 ]; do
  case "$1" in
    -h|--help)
      usage
      exit 0
      ;;
    --pull)
      PULL=1
      if [ $# -ge 2 ] && [[ "$2" != -* ]]; then
        # Treat $2 as adb-serial if input-dir is already captured OR $2 looks like a serial
        # (contains ':' or starts with 'emulator-') or there are more positional args ahead.
        if [ "${#POSITIONAL[@]}" -ge 1 ] || [[ "$2" == *:* ]] || [[ "$2" == emulator-* ]] || { [ $# -ge 3 ] && [[ "$3" != -* ]]; }; then
          ADB_SERIAL="$2"
          shift 2
          continue
        fi
      fi
      shift
      ;;
    --pull=*)
      PULL=1
      ADB_SERIAL="${1#*=}"
      shift
      ;;
    --stocks)
      [ $# -ge 2 ] || { echo "Error: --stocks requires a value" >&2; exit 1; }
      STOCKS="$2"
      shift 2
      ;;
    --grain)
      [ $# -ge 2 ] || { echo "Error: --grain requires a value" >&2; exit 1; }
      GRAIN="$2"
      shift 2
      ;;
    --tonemap-log)
      [ $# -ge 2 ] || { echo "Error: --tonemap-log requires a value" >&2; exit 1; }
      TONEMAP_LOG="$2"
      shift 2
      ;;
    --luts-dir)
      [ $# -ge 2 ] || { echo "Error: --luts-dir requires a value" >&2; exit 1; }
      LUTS_DIR="$2"
      shift 2
      ;;
    -*)
      echo "Error: unknown option '$1'" >&2
      usage >&2
      exit 1
      ;;
    *)
      POSITIONAL+=("$1")
      shift
      ;;
  esac
done

if [ "${#POSITIONAL[@]}" -lt 1 ] || [ "${#POSITIONAL[@]}" -gt 2 ]; then
  echo "Error: expected <input-dir> [output-dir]" >&2
  usage >&2
  exit 1
fi

INPUT_DIR="${POSITIONAL[0]}"
if [ "${#POSITIONAL[@]}" -eq 2 ]; then
  OUTPUT_DIR="${POSITIONAL[1]}"
else
  OUTPUT_DIR="${INPUT_DIR%/}/developed"
fi

# Auto-configure Java 17 & Android SDK toolchain matching scripts/verify.sh
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "${JAVA_HOME}/bin/java" ]; then
  if [ -O "/tmp/android-toolchain/jdk17" ] && [ -x "/tmp/android-toolchain/jdk17/bin/java" ]; then
    export JAVA_HOME="/tmp/android-toolchain/jdk17"
  fi
fi
if [ -n "${JAVA_HOME:-}" ]; then
  export PATH="${JAVA_HOME}/bin:${PATH}"
fi

if [ -z "${ANDROID_HOME:-}" ] || [ ! -d "${ANDROID_HOME}" ]; then
  if [ -n "${ANDROID_SDK_ROOT:-}" ] && [ -d "${ANDROID_SDK_ROOT}" ]; then
    export ANDROID_HOME="${ANDROID_SDK_ROOT}"
  elif [ -O "/tmp/android-toolchain/android-sdk" ] && [ -d "/tmp/android-toolchain/android-sdk" ]; then
    export ANDROID_HOME="/tmp/android-toolchain/android-sdk"
  fi
fi
if [ -n "${ANDROID_HOME:-}" ]; then
  export ANDROID_SDK_ROOT="${ANDROID_HOME}"
fi

mkdir -p "$INPUT_DIR" "$OUTPUT_DIR"
ABS_INPUT_DIR="$(cd "$INPUT_DIR" && pwd)"
ABS_OUTPUT_DIR="$(cd "$OUTPUT_DIR" && pwd)"
ABS_LUTS_DIR="$(cd "$LUTS_DIR" && pwd)"

if [ "$PULL" -eq 1 ]; then
  # shellcheck source=../../scripts/adb-common.sh
  source "$REPO_ROOT/scripts/adb-common.sh"
  ADB_BIN="$(resolve_adb "$APP_DIR")" || {
    echo "Error: Could not find adb on PATH, in local.properties sdk.dir, ANDROID_HOME, or /tmp/android-toolchain/android-sdk." >&2
    exit 1
  }
  connect_and_select_adb_target "$ADB_BIN" "$ADB_SERIAL"
  "$ADB_BIN" pull "/sdcard/Android/data/com.epod.camera/files/raw_captures/." "$ABS_INPUT_DIR"
fi

GRADLE_PROPS=(
  "-PrawInput=$ABS_INPUT_DIR"
  "-PrawOutput=$ABS_OUTPUT_DIR"
  "-PrawLutsDir=$ABS_LUTS_DIR"
)
if [ -n "$STOCKS" ]; then
  GRADLE_PROPS+=("-PrawStocks=$STOCKS")
fi
if [ -n "$GRAIN" ]; then
  GRADLE_PROPS+=("-PrawGrain=$GRAIN")
fi
if [ -n "$TONEMAP_LOG" ]; then
  GRADLE_PROPS+=("-PrawTonemapLog=$TONEMAP_LOG")
fi

cd "$APP_DIR"
exec ./gradlew :app:redevelopRaw --console=plain "${GRADLE_PROPS[@]}"
