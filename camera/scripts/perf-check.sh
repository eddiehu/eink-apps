#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
exec "$APP_DIR/../scripts/epod-perf-check.sh" \
  --app-dir "$APP_DIR" \
  --app-id "com.epod.camera" \
  --app-label "Camera" \
  --usage-cmd "./camera/scripts/perf-check.sh" \
  --deploy-hint "./camera/scripts/adb-deploy.sh" \
  --cpu-desc "10-second idle / viewfinder CPU % sample (/proc/<pid>/stat)" \
  "$@"
