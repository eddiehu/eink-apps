#!/usr/bin/env bash
set -euo pipefail

WORKFLOW=""
USAGE_CMD=""
VERSION_ARG=""

usage() {
  cat <<EOF
Usage: ${USAGE_CMD:-./scripts/epod-publish-release.sh} [version]

Triggers the GitHub Actions Obtainium release workflow ($WORKFLOW).
If [version] is omitted, CI automatically increments the latest release by +1 (v1, v2, v3, ...).
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --workflow)
      WORKFLOW="$2"
      shift 2
      ;;
    --usage-cmd)
      USAGE_CMD="$2"
      shift 2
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

if [ -n "$VERSION_ARG" ]; then
  gh workflow run "$WORKFLOW" -f version="$VERSION_ARG"
else
  gh workflow run "$WORKFLOW"
fi

echo "Workflow triggered. Follow progress with:"
echo "  gh run watch"
