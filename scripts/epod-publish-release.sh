#!/usr/bin/env bash
set -euo pipefail

WORKFLOW=""
CI_WORKFLOW=""
USAGE_CMD=""
VERSION_ARG=""
WAIT_FOR_CI=true

usage() {
  cat <<EOF
Usage: ${USAGE_CMD:-./scripts/epod-publish-release.sh} [--no-wait] [version]

Triggers the GitHub Actions Obtainium release workflow ($WORKFLOW).
If [version] is omitted, CI automatically increments the latest release by +1 (v1, v2, v3, ...).
By default, waits for any in-progress app CI run on main before triggering the release workflow
(pass --no-wait to trigger immediately; the release workflow itself also waits for in-progress CI).
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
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
    --no-wait)
      WAIT_FOR_CI=false
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      VERSION_ARG="$1"
      shift
      ;;
  esac
done

if [ -z "$WORKFLOW" ]; then
  echo "Error: --workflow is required." >&2
  exit 1
fi

if ! command -v gh >/dev/null 2>&1; then
  echo "Error: GitHub CLI (gh) is not installed or not on PATH." >&2
  exit 1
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
