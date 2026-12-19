#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
exec "$APP_DIR/../scripts/epod-publish-release.sh" \
  --app-dir "$APP_DIR" \
  --app-module "camera" \
  --app-title "Camera" \
  --tag-prefix "camera-" \
  --asset-prefix "epod-camera" \
  --workflow "release-camera.yml" \
  --ci-workflow "camera-ci.yml" \
  --usage-cmd "./camera/scripts/publish-release.sh" \
  "$@"
