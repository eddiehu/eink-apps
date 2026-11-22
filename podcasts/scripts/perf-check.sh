#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
exec "$APP_DIR/../scripts/epod-perf-check.sh" \
  --app-dir "$APP_DIR" \
  --app-id "com.epod.podcasts" \
  --app-label "Podcasts" \
  --usage-cmd "./podcasts/scripts/perf-check.sh" \
  --deploy-hint "./podcasts/scripts/adb-deploy.sh" \
  --cpu-desc "10-second idle / background playback CPU % sample (/proc/<pid>/stat)" \
  "$@"
