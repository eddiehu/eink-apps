#!/usr/bin/env bash
set -euo pipefail

APP_DIR=""
APP_MODULE=""
APP_TITLE=""
TAG_PREFIX=""
ASSET_PREFIX=""
WORKFLOW=""
CI_WORKFLOW=""
USAGE_CMD=""
VERSION_ARG=""
WAIT_FOR_CI=true
MODE="local"
EXPLICIT_LOCAL=false
EXPLICIT_REMOTE=false
STAGE_DIR=""

cleanup_stage_dir() {
  if [ -n "${STAGE_DIR:-}" ]; then
    rm -rf "$STAGE_DIR"
  fi
}
trap cleanup_stage_dir EXIT

usage() {
  cat <<EOF
Usage: ${USAGE_CMD:-./scripts/epod-publish-release.sh} [--local | --remote] [--no-wait] [version]

Publishes a signed Obtainium GitHub Release for ${APP_TITLE:-the app}.
By default, builds, verifies, signs locally, and publishes via gh release when
local signing config is present (${APP_MODULE:-<app>}/keystore.properties or
EPOD_KEYSTORE_* env vars); otherwise falls back to --remote (${WORKFLOW:-GitHub Actions}).

Options:
  --local      Force local signed build + upload (fails if no local signing config)
  --remote     Dispatch the GitHub Actions release workflow (${WORKFLOW:-release-*.yml})
  --no-wait    With --remote, skip waiting for in-progress CI on main before dispatching
  -h, --help   Show this help

If [version] is omitted, automatically increments the highest existing release tag by +1 (v1, v2, ...).
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --app-dir)
      APP_DIR="$2"
      shift 2
      ;;
    --app-module)
      APP_MODULE="$2"
      shift 2
      ;;
    --app-title)
      APP_TITLE="$2"
      shift 2
      ;;
    --tag-prefix)
      TAG_PREFIX="$2"
      shift 2
      ;;
    --asset-prefix)
      ASSET_PREFIX="$2"
      shift 2
      ;;
    --workflow)
      WORKFLOW="$2"
      shift 2
      ;;
    --ci-workflow)
      CI_WORKFLOW="$2"
      shift 2
      ;;
    --usage-cmd)
      USAGE_CMD="$2"
      shift 2
      ;;
    --local)
      MODE="local"
      EXPLICIT_LOCAL=true
      shift
      ;;
    --remote)
      MODE="remote"
      EXPLICIT_REMOTE=true
      shift
      ;;
    --no-wait)
      WAIT_FOR_CI=false
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      echo "Error: unknown option '$1'" >&2
      usage >&2
      exit 1
      ;;
    *)
      if [ -n "$VERSION_ARG" ]; then
        echo "Error: unexpected extra argument '$1'" >&2
        usage >&2
        exit 1
      fi
      VERSION_ARG="$1"
      shift
      ;;
  esac
done

if [ "$EXPLICIT_LOCAL" = "true" ] && [ "$EXPLICIT_REMOTE" = "true" ]; then
  echo "Error: --local and --remote are mutually exclusive." >&2
  exit 1
fi

if ! command -v gh >/dev/null 2>&1; then
  echo "Error: GitHub CLI (gh) is not installed or not on PATH." >&2
  exit 1
fi

has_local_signing_config() {
  if [ -n "$APP_DIR" ] && [ -f "$APP_DIR/keystore.properties" ]; then
    return 0
  fi
  if [ -n "${EPOD_KEYSTORE_FILE:-}" ] && [ -n "${EPOD_KEYSTORE_PASSWORD:-}" ] && [ -n "${EPOD_KEY_ALIAS:-}" ] && [ -n "${EPOD_KEY_PASSWORD:-}" ]; then
    return 0
  fi
  return 1
}

if [ "$MODE" = "local" ]; then
  if [ -z "$APP_DIR" ] || [ -z "$APP_MODULE" ] || [ -z "$APP_TITLE" ] || [ -z "$TAG_PREFIX" ] || [ -z "$ASSET_PREFIX" ]; then
    if [ "$EXPLICIT_LOCAL" = "true" ]; then
      echo "Error: --local requires --app-dir, --app-module, --app-title, --tag-prefix, and --asset-prefix." >&2
      exit 1
    fi
    echo "Notice: Local release metadata not configured; falling back to remote GitHub Actions release ($WORKFLOW)."
    MODE="remote"
  elif ! has_local_signing_config; then
    if [ "$EXPLICIT_LOCAL" = "true" ]; then
      echo "Error: No local signing config found. Configure $APP_DIR/keystore.properties or export EPOD_KEYSTORE_FILE, EPOD_KEYSTORE_PASSWORD, EPOD_KEY_ALIAS, and EPOD_KEY_PASSWORD." >&2
      exit 1
    fi
    echo "Notice: No local signing config found ($APP_DIR/keystore.properties or EPOD_KEYSTORE_* env vars); falling back to remote GitHub Actions release ($WORKFLOW)."
    MODE="remote"
  fi
fi

inspect_ci_run() {
  local run_line="$1"
  local context_label="$2"
  local run_id run_status run_conclusion run_sha run_url run_short_sha
  IFS='|' read -r run_id run_status run_conclusion run_sha run_url <<< "$run_line"
  run_short_sha="${run_sha:0:7}"

  if [ "$run_status" != "completed" ]; then
    echo "Waiting for in-progress $CI_WORKFLOW on $context_label ($run_short_sha): $run_url"
    gh run watch "$run_id" --exit-status
  elif [ "$run_conclusion" = "success" ]; then
    echo "Latest $CI_WORKFLOW passed on $context_label ($run_short_sha): $run_url"
  elif [ "$run_conclusion" = "failure" ] || [ "$run_conclusion" = "timed_out" ]; then
    echo "Error: latest $CI_WORKFLOW on $context_label ($run_short_sha) ended with '$run_conclusion': $run_url" >&2
    echo "Fix CI on main before triggering a release (or pass --no-wait to bypass)." >&2
    exit 1
  fi
}

configure_local_toolchain() {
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
}

run_remote_release() {
  if [ -z "$WORKFLOW" ]; then
    echo "Error: --workflow is required for remote releases." >&2
    exit 1
  fi

  if [ "$WAIT_FOR_CI" = "true" ] && [ -n "$CI_WORKFLOW" ]; then
    MAIN_SHA=$(gh api "repos/{owner}/{repo}/commits/main" --jq '.sha' 2>/dev/null || true)
    if [ -n "$MAIN_SHA" ]; then
      SHORT_SHA="${MAIN_SHA:0:7}"
      RUNS_API="repos/{owner}/{repo}/actions/workflows/${CI_WORKFLOW}/runs?head_sha=${MAIN_SHA}&per_page=10"
      LATEST_MAIN_RUN=$(gh api "$RUNS_API" --jq '
        (.workflow_runs | sort_by(.created_at) | reverse) as $runs
        | ($runs | map(select(.status != "completed"))[0] // $runs[0])
        | if . == null then "" else "\(.id)|\(.status)|\(.conclusion // "none")|\(.head_sha)|\(.html_url)" end
      ' 2>/dev/null || true)

      if [ -n "$LATEST_MAIN_RUN" ]; then
        inspect_ci_run "$LATEST_MAIN_RUN" "main"
      else
        PUSH_RUNS_API="repos/{owner}/{repo}/actions/workflows/${CI_WORKFLOW}/runs?branch=main&event=push&per_page=10"
        LATEST_PUSH_RUN=$(gh api "$PUSH_RUNS_API" --jq '
          (.workflow_runs | sort_by(.created_at) | reverse)[0]
          | if . == null then "" else "\(.id)|\(.status)|\(.conclusion // "none")|\(.head_sha)|\(.html_url)" end
        ' 2>/dev/null || true)
        if [ -n "$LATEST_PUSH_RUN" ]; then
          inspect_ci_run "$LATEST_PUSH_RUN" "main (latest push; none on $SHORT_SHA)"
        fi
      fi
    fi
  fi

  if [ -n "$VERSION_ARG" ]; then
    gh workflow run "$WORKFLOW" -f version="$VERSION_ARG"
  else
    gh workflow run "$WORKFLOW"
  fi

  echo "Workflow triggered. Follow progress with:"
  echo "  gh run watch"
}

run_local_release() {
  local repo_root head_sha origin_main_sha raw_num max_num
  local version_num version_name tag_name version_code asset_name
  local target_sha short_target_sha latest_completed latest_conclusion latest_url
  local skip_local_verify=false

  repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

  if [ -n "$(cd "$repo_root" && git status --porcelain)" ]; then
    echo "Error: Git working tree is dirty. Commit or stash changes before publishing a local release." >&2
    exit 1
  fi

  (cd "$repo_root" && git fetch origin main --quiet)
  head_sha="$(cd "$repo_root" && git rev-parse HEAD)"
  origin_main_sha="$(cd "$repo_root" && git rev-parse origin/main)"
  if [ "$head_sha" != "$origin_main_sha" ]; then
    echo "Error: HEAD (${head_sha:0:7}) does not match origin/main (${origin_main_sha:0:7}). Merge and push to origin/main before publishing a local release (or pass --remote)." >&2
    exit 1
  fi

  if [ -n "$VERSION_ARG" ]; then
    raw_num="${VERSION_ARG#${TAG_PREFIX}}"
    raw_num="${raw_num#v}"
  else
    local release_tags
    if ! release_tags="$(gh release list --limit 200 --json tagName --jq '.[].tagName')"; then
      echo "Error: Failed to query existing GitHub releases via 'gh release list'." >&2
      exit 1
    fi
    max_num="$(printf '%s\n' "$release_tags" \
      | sed -n "s/^${TAG_PREFIX}v\([0-9][0-9]*\)\$/\1/p" \
      | sort -n \
      | tail -n 1)"
    max_num="${max_num:-0}"
    raw_num=$((max_num + 1))
  fi

  if ! [[ "$raw_num" =~ ^[0-9]+$ ]] || [ "$raw_num" -lt 1 ]; then
    echo "Error: Expected positive integer version (got '$raw_num')." >&2
    exit 1
  fi

  version_num="$raw_num"
  version_name="v${version_num}"
  tag_name="${TAG_PREFIX}v${version_num}"
  version_code=$((1000 + version_num))
  asset_name="${ASSET_PREFIX}-${version_name}.apk"

  echo "Preparing local release $tag_name (versionName=$version_name, versionCode=$version_code)"

  if [ -n "$CI_WORKFLOW" ]; then
    target_sha="$(cd "$repo_root" && git log -n 1 --format=%H HEAD -- "$APP_MODULE" core-eink core-common ".github/workflows/${CI_WORKFLOW}" 2>/dev/null || true)"
    if [ -z "$target_sha" ]; then
      target_sha="$head_sha"
    fi
    short_target_sha="${target_sha:0:7}"

    latest_completed=$(gh api "repos/{owner}/{repo}/actions/workflows/${CI_WORKFLOW}/runs?head_sha=${target_sha}&per_page=10" --jq '
      (.workflow_runs | sort_by(.created_at) | reverse)
      | map(select(.status == "completed"))[0]
      | if . == null then "" else "\(.conclusion // "none")|\(.html_url)" end
    ' 2>/dev/null || true)

    if [ -n "$latest_completed" ]; then
      IFS='|' read -r latest_conclusion latest_url <<< "$latest_completed"
      if [ "$latest_conclusion" = "success" ]; then
        skip_local_verify=true
        echo "Skipping redundant local verification: latest $CI_WORKFLOW passed on $short_target_sha ($latest_url)."
      elif [ "$latest_conclusion" = "failure" ] || [ "$latest_conclusion" = "timed_out" ]; then
        echo "Error: latest $CI_WORKFLOW ended with '$latest_conclusion' on $short_target_sha ($latest_url). Refusing to publish release." >&2
        exit 1
      fi
    fi
  fi

  configure_local_toolchain

  if [ "$skip_local_verify" != "true" ]; then
    echo "Running full local verification matching CI for $APP_MODULE..."
    "$repo_root/scripts/verify.sh" "$APP_MODULE" --unit --lint --screenshots
    if [ "$APP_MODULE" = "reader" ]; then
      (cd "$APP_DIR" && ./gradlew :reader-backends:test :core-common:test)
    elif [ "$APP_MODULE" = "podcasts" ]; then
      (cd "$APP_DIR" && ./gradlew :core-common:test)
    fi
  fi

  echo "Building signed release APK ($APP_MODULE, versionCode=$version_code, versionName=$version_name)..."
  (cd "$APP_DIR" && ./gradlew :app:assembleRelease -PversionCode="$version_code" -PversionName="$version_name")

  local release_dir signed_apk unsigned_apk staged_apk
  release_dir="$APP_DIR/app/build/outputs/apk/release"
  signed_apk="$release_dir/app-release.apk"
  unsigned_apk="$release_dir/app-release-unsigned.apk"

  if [ ! -f "$signed_apk" ]; then
    if [ -f "$unsigned_apk" ]; then
      echo "Error: Found only $unsigned_apk; refusing to publish an unsigned APK." >&2
      echo "Hint: Verify $APP_DIR/keystore.properties or EPOD_KEYSTORE_* env vars point to an existing keystore file with valid credentials." >&2
    else
      echo "Error: Expected signed APK at $signed_apk was not generated." >&2
    fi
    exit 1
  fi

  STAGE_DIR="$(mktemp -d)"
  staged_apk="${STAGE_DIR}/${asset_name}"
  cp "$signed_apk" "$staged_apk"
  ls -lh "$staged_apk"

  if gh release view "$tag_name" >/dev/null 2>&1; then
    echo "Release $tag_name already exists; uploading updated $asset_name..."
    gh release upload "$tag_name" "$staged_apk" --clobber
  else
    echo "Creating GitHub Release $tag_name..."
    gh release create "$tag_name" "$staged_apk" \
      --target "$head_sha" \
      --title "${APP_TITLE} ${version_name}" \
      --generate-notes
  fi

  echo "Published local release $tag_name."
}

if [ "$MODE" = "remote" ]; then
  run_remote_release
else
  run_local_release
fi
