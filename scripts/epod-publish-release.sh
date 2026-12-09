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

if [ "$WAIT_FOR_CI" = "true" ] && [ -n "$CI_WORKFLOW" ]; then
  MAIN_SHA=$(gh api "repos/{owner}/{repo}/commits/main" --jq '.sha' 2>/dev/null || true)
  if [ -n "$MAIN_SHA" ]; then
    SHORT_SHA="${MAIN_SHA:0:7}"
    RUNS_API="repos/{owner}/{repo}/actions/workflows/${CI_WORKFLOW}/runs?head_sha=${MAIN_SHA}&per_page=10"
    SUCCESS_URL=$(gh api "$RUNS_API" --jq '[.workflow_runs[] | select(.status == "completed" and .conclusion == "success")][0].html_url // ""' 2>/dev/null || true)
    if [ -n "$SUCCESS_URL" ]; then
      echo "$CI_WORKFLOW already passed on main ($SHORT_SHA): $SUCCESS_URL"
    else
      ACTIVE_LINE=$(gh api "$RUNS_API" --jq '[.workflow_runs[] | select(.status != "completed")][0] | select(.) | "\(.id) \(.html_url)"' 2>/dev/null || true)
      if [ -n "$ACTIVE_LINE" ]; then
        ACTIVE_ID="${ACTIVE_LINE%% *}"
        ACTIVE_URL="${ACTIVE_LINE#* }"
        echo "Waiting for in-progress $CI_WORKFLOW on main ($SHORT_SHA): $ACTIVE_URL"
        gh run watch "$ACTIVE_ID" --exit-status
      else
        FAILED_LINE=$(gh api "$RUNS_API" --jq '[.workflow_runs[] | select(.status == "completed")][0] | select(.conclusion == "failure" or .conclusion == "timed_out") | "\(.conclusion) \(.html_url)"' 2>/dev/null || true)
        if [ -n "$FAILED_LINE" ]; then
          echo "Error: $CI_WORKFLOW did not pass on main ($SHORT_SHA): $FAILED_LINE" >&2
          echo "Fix CI on main before triggering a release (or pass --no-wait to bypass)." >&2
          exit 1
        fi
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
