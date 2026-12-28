#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  cat <<'EOF'
Usage: ./scripts/verify.sh <core-eink|reader|podcasts|camera|kompakt-utilities|adb-beam-helper|all> [options]

Options:
  --unit           Run non-screenshot unit tests (qualified per-module tasks; test.sh for kompakt-utilities)
  --lint           Run Android lint (lintDebug / build.sh for kompakt-utilities)
  --compile        Run fast debug + unit-test Kotlin compile checks (build.sh for kompakt-utilities)
  --screenshots    Run Roborazzi screenshot verification (separate Gradle call)
  --record         Record Roborazzi reference screenshots (separate Gradle call)
  --tests <glob>   Filter tests (passed as --tests <glob>)
  --stop-daemons   Stop the module's Gradle daemon after running (auto-enabled for 'all')
  --no-daemon      Pass --no-daemon -Dkotlin.compiler.execution.strategy=in-process
  -h, --help       Show this help

Default when no mode flag is given: --unit --lint
EOF
}

if [ $# -lt 1 ]; then
  usage >&2
  exit 1
fi

case "$1" in
  -h|--help)
    usage
    exit 0
    ;;
  core-eink|reader|podcasts|camera|kompakt-utilities|adb-beam-helper|all)
    TARGET="$1"
    shift
    ;;
  *)
    echo "Error: unknown module '$1' (expected core-eink, reader, podcasts, camera, kompakt-utilities, adb-beam-helper, or all)" >&2
    usage >&2
    exit 1
    ;;
esac

RUN_UNIT=0
RUN_LINT=0
RUN_COMPILE=0
RUN_VERIFY_SHOTS=0
RUN_RECORD_SHOTS=0
STOP_DAEMONS=0
NO_DAEMON=0
TEST_FILTER=""

while [ $# -gt 0 ]; do
  case "$1" in
    --unit) RUN_UNIT=1; shift ;;
    --lint) RUN_LINT=1; shift ;;
    --compile) RUN_COMPILE=1; shift ;;
    --screenshots) RUN_VERIFY_SHOTS=1; shift ;;
    --record) RUN_RECORD_SHOTS=1; shift ;;
    --stop-daemons) STOP_DAEMONS=1; shift ;;
    --no-daemon) NO_DAEMON=1; shift ;;
    --tests)
      if [ $# -lt 2 ]; then
        echo "Error: --tests requires a pattern argument" >&2
        exit 1
      fi
      TEST_FILTER="$2"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Error: unknown option '$1'" >&2
      usage >&2
      exit 1
      ;;
  esac
done

if [ "$RUN_VERIFY_SHOTS" -eq 1 ] && [ "$RUN_RECORD_SHOTS" -eq 1 ]; then
  echo "Error: --screenshots and --record are mutually exclusive" >&2
  exit 1
fi

if [ "$RUN_UNIT" -eq 0 ] && [ "$RUN_LINT" -eq 0 ] && [ "$RUN_COMPILE" -eq 0 ] && [ "$RUN_VERIFY_SHOTS" -eq 0 ] && [ "$RUN_RECORD_SHOTS" -eq 0 ]; then
  RUN_UNIT=1
  RUN_LINT=1
fi

# Auto-configure Java 17 & Android SDK toolchain when not already exported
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

if [ "$TARGET" = "all" ]; then
  MODULES=(core-eink reader podcasts camera kompakt-utilities adb-beam-helper)
  STOP_DAEMONS=1
else
  MODULES=("$TARGET")
fi

EXTRA_GRADLE_ARGS=()
if [ "$NO_DAEMON" -eq 1 ]; then
  EXTRA_GRADLE_ARGS+=(--no-daemon -Dkotlin.compiler.execution.strategy=in-process)
fi

resolve_filtered_test_subproject() {
  local mod="$1"
  local filter="$2"
  python3 - "$REPO_ROOT" "$mod" "$filter" <<'PY'
import re, sys
from pathlib import Path

repo_root = Path(sys.argv[1])
mod = sys.argv[2]
flt = sys.argv[3]

if "com.epod.common" in flt:
    print(":core-common:test|" + str(repo_root / "core-common"))
    sys.exit(0)
if mod == "reader" and "com.epod.reader.backends" in flt:
    print(":reader-backends:test|" + str(repo_root / "reader" / "backends"))
    sys.exit(0)
if "com.epod.reader." in flt or "com.epod.podcasts." in flt or "com.epod.camera." in flt:
    print(":app:testDebugUnitTest|" + str(repo_root / mod / "app"))
    sys.exit(0)

PKG_SEGMENTS = {
    "com", "epod", "reader", "podcasts", "camera", "common", "backends",
    "data", "ui", "api", "engine", "playback", "screens",
    "components", "screenshot", "testutil",
}
raw_tokens = [t for t in re.split(r"[.*$,/()\s]+", flt.replace("*", "")) if t]
class_tokens = [t for t in raw_tokens if len(t) >= 3 and t not in PKG_SEGMENTS]

def matches_dir(test_root: Path) -> bool:
    if not test_root.is_dir() or not class_tokens:
        return False
    for p in test_root.rglob("*"):
        if p.suffix not in (".kt", ".java"):
            continue
        stem = p.stem
        if any(tok in stem for tok in class_tokens):
            return True
    return False

if matches_dir(repo_root / "core-common" / "src" / "test"):
    print(":core-common:test|" + str(repo_root / "core-common"))
elif mod == "reader" and matches_dir(repo_root / "reader" / "backends" / "src" / "test"):
    print(":reader-backends:test|" + str(repo_root / "reader" / "backends"))
else:
    print(":app:testDebugUnitTest|" + str(repo_root / mod / "app"))
PY
}

run_module() {
  local mod="$1"
  local mod_dir="${REPO_ROOT}/${mod}"

  if [ "$mod" = "kompakt-utilities" ] || [ "$mod" = "adb-beam-helper" ]; then
    echo "=== verify.sh: ${mod} ==="
    if [ "$RUN_UNIT" -eq 1 ]; then
      "${REPO_ROOT}/${mod}/scripts/test.sh"
    fi
    if [ "$RUN_COMPILE" -eq 1 ] || [ "$RUN_LINT" -eq 1 ]; then
      "${REPO_ROOT}/${mod}/scripts/build.sh"
    fi
    return 0
  fi

  local shot_prefix=""
  if [ "$mod" != "core-eink" ]; then
    shot_prefix=":app:"
  fi

  echo "=== verify.sh: ${mod} ==="

  local is_screenshot_filter=0
  if [ -n "$TEST_FILTER" ] && [[ "${TEST_FILTER,,}" == *screenshot* ]]; then
    is_screenshot_filter=1
  fi

  local run_phase1_unit="$RUN_UNIT"
  local run_phase2_shots=0
  if [ "$RUN_VERIFY_SHOTS" -eq 1 ] || [ "$RUN_RECORD_SHOTS" -eq 1 ]; then
    run_phase2_shots=1
  fi

  if [ -n "$TEST_FILTER" ]; then
    if [ "$run_phase1_unit" -eq 1 ] && [ "$run_phase2_shots" -eq 1 ]; then
      if [ "$is_screenshot_filter" -eq 1 ]; then
        run_phase1_unit=0
      else
        run_phase2_shots=0
      fi
    elif [ "$run_phase1_unit" -eq 1 ] && [ "$run_phase2_shots" -eq 0 ] && [ "$is_screenshot_filter" -eq 1 ]; then
      echo "Error: screenshot test filter '$TEST_FILTER' requires --screenshots or --record (not --unit)" >&2
      exit 1
    fi
  fi

  # Phase 1: non-Roborazzi tasks (kept strictly separate so isRoborazziRun stays false)
  local phase1_tasks=()
  local test_results_root="$mod_dir"
  if [ "$RUN_COMPILE" -eq 1 ]; then
    if [ "$mod" = "core-eink" ]; then
      phase1_tasks+=(compileDebugKotlin compileDebugUnitTestKotlin)
    elif [ "$mod" = "reader" ]; then
      phase1_tasks+=(":app:compileDebugKotlin" ":app:compileDebugUnitTestKotlin" ":reader-backends:compileTestKotlin" ":core-common:compileTestKotlin")
    else
      phase1_tasks+=(":app:compileDebugKotlin" ":app:compileDebugUnitTestKotlin")
    fi
  fi
  if [ "$run_phase1_unit" -eq 1 ]; then
    if [ -n "$TEST_FILTER" ] && [ "$mod" != "core-eink" ]; then
      local resolved
      resolved="$(resolve_filtered_test_subproject "$mod" "$TEST_FILTER")"
      local subproject_task="${resolved%%|*}"
      test_results_root="${resolved#*|}"
      phase1_tasks+=("$subproject_task" --tests "$TEST_FILTER")
    elif [ "$mod" = "core-eink" ]; then
      phase1_tasks+=(testDebugUnitTest)
      if [ -n "$TEST_FILTER" ]; then
        phase1_tasks+=(--tests "$TEST_FILTER")
      fi
    elif [ "$mod" = "reader" ]; then
      phase1_tasks+=(":app:testDebugUnitTest" ":reader-backends:test" ":core-common:test")
    else
      phase1_tasks+=(":app:testDebugUnitTest")
      if [ "$TARGET" != "all" ]; then
        phase1_tasks+=(":core-common:test")
      fi
    fi
  fi
  if [ "$RUN_LINT" -eq 1 ]; then
    if [ "$mod" = "core-eink" ]; then
      phase1_tasks+=(lintDebug)
    else
      phase1_tasks+=(":app:lintDebug")
    fi
  fi

  verify_matched_tests() {
    local filter="$1"
    local search_root="${2:-$mod_dir}"
    local total=0
    total=$(python3 - "$search_root" <<'PY'
import sys, xml.etree.ElementTree as ET
from pathlib import Path
root = Path(sys.argv[1])
count = 0
for xml_path in root.glob("**/build/test-results/**/TEST-*.xml"):
    try:
        t = int(ET.parse(xml_path).getroot().attrib.get("tests", "0"))
        count += t
    except Exception:
        pass
print(count)
PY
)
    if [ "${total:-0}" -le 0 ]; then
      echo "Error: --tests '$filter' matched 0 tests in ${mod}" >&2
      exit 1
    fi
  }

  clear_test_results() {
    local clear_root="${1:-$mod_dir}"
    find "$clear_root" -type d -path "*/build/test-results" -exec rm -rf {} + 2>/dev/null || true
  }

  if [ "${#phase1_tasks[@]}" -gt 0 ]; then
    if [ -n "$TEST_FILTER" ] && [ "$run_phase1_unit" -eq 1 ]; then
      clear_test_results "$test_results_root"
    fi
    (
      cd "$mod_dir"
      ./gradlew "${EXTRA_GRADLE_ARGS[@]}" "${phase1_tasks[@]}"
    )
    if [ -n "$TEST_FILTER" ] && [ "$run_phase1_unit" -eq 1 ]; then
      verify_matched_tests "$TEST_FILTER" "$test_results_root"
    fi
  fi

  # Phase 2: Roborazzi screenshot tasks (always a separate Gradle invocation)
  if [ "$run_phase2_shots" -eq 1 ]; then
    local shot_task="${shot_prefix}verifyRoborazziDebug"
    if [ "$RUN_RECORD_SHOTS" -eq 1 ]; then
      shot_task="${shot_prefix}recordRoborazziDebug"
    fi
    local phase2_tasks=("$shot_task")
    if [ -n "$TEST_FILTER" ]; then
      phase2_tasks+=(--tests "$TEST_FILTER")
      clear_test_results
    fi
    (
      cd "$mod_dir"
      ./gradlew "${EXTRA_GRADLE_ARGS[@]}" "${phase2_tasks[@]}"
    )
    if [ -n "$TEST_FILTER" ]; then
      verify_matched_tests "$TEST_FILTER"
    fi
  fi

  if [ "$STOP_DAEMONS" -eq 1 ] && [ "$NO_DAEMON" -eq 0 ]; then
    (
      cd "$mod_dir"
      ./gradlew --stop >/dev/null 2>&1 || true
    )
  fi
}

for mod in "${MODULES[@]}"; do
  run_module "$mod"
done
