#!/usr/bin/env bash
set -euo pipefail

if [ "${1:-}" = "-h" ] || [ "${1:-}" = "--help" ]; then
  cat <<'EOF'
Usage: ./podcasts/scripts/publish-release.sh [version]

Triggers the GitHub Actions Obtainium release workflow (release-podcasts.yml).
If [version] is omitted, CI automatically increments the latest release by +1 (v1, v2, v3, ...).
EOF
  exit 0
fi

if ! command -v gh >/dev/null 2>&1; then
  echo "Error: GitHub CLI (gh) is not installed or not on PATH." >&2
  exit 1
fi

if [ $# -gt 0 ] && [ -n "$1" ]; then
  gh workflow run release-podcasts.yml -f version="$1"
else
  gh workflow run release-podcasts.yml
fi

echo "Workflow triggered. Follow progress with:"
echo "  gh run watch"
