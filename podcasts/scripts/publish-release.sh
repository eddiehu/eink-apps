#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
exec "$APP_DIR/../scripts/epod-publish-release.sh" \
  --app-dir "$APP_DIR" \
  --app-module "podcasts" \
  --app-title "Podcasts" \
  --tag-prefix "podcasts-" \
  --asset-prefix "epod-podcasts" \
  --workflow "release-podcasts.yml" \
  --ci-workflow "podcasts-ci.yml" \
  --usage-cmd "./podcasts/scripts/publish-release.sh" \
  "$@"
