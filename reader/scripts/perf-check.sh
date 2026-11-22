#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
exec "$APP_DIR/../scripts/epod-perf-check.sh" \
  --app-dir "$APP_DIR" \
  --app-id "com.epod.reader" \
  --app-label "Reader" \
  --usage-cmd "./reader/scripts/perf-check.sh" \
  --deploy-hint "./reader/scripts/adb-deploy.sh" \
  "$@"
