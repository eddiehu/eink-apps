#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
exec "$APP_DIR/../scripts/epod-adb-deploy.sh" \
  --app-dir "$APP_DIR" \
  --app-id "com.epod.reader" \
  --app-label "reader" \
  --usage-cmd "./reader/scripts/adb-deploy.sh" \
  "$@"
