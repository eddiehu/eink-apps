#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
exec "$APP_DIR/../scripts/epod-publish-release.sh" \
  --workflow "release-kompakt-utilities.yml" \
  --ci-workflow "kompakt-utilities-ci.yml" \
  --usage-cmd "./kompakt-utilities/scripts/publish-release.sh" \
  "$@"
