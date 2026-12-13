#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
exec "$APP_DIR/../scripts/epod-publish-release.sh" \
  --app-dir "$APP_DIR" \
  --app-module "reader" \
  --app-title "Reader" \
  --tag-prefix "reader-" \
  --asset-prefix "epod-reader" \
  --workflow "release-reader.yml" \
  --ci-workflow "reader-ci.yml" \
  --usage-cmd "./reader/scripts/publish-release.sh" \
  "$@"
