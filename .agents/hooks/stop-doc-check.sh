#!/usr/bin/env bash
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

exec python3 -c '
import json
import os
import subprocess
import sys


def allow() -> None:
    print(json.dumps({"decision": "allow"}))
    sys.exit(0)


try:
    script_dir = sys.argv[1]
    raw_input = sys.stdin.read().strip()
    payload = json.loads(raw_input) if raw_input else {}
    if not isinstance(payload, dict):
        allow()

    if payload.get("continuationActive") is True:
        allow()
    if payload.get("terminationReason") != "NO_TOOL_CALL":
        allow()
    if payload.get("fullyIdle") is False:
        allow()

    repo_root = os.path.abspath(os.path.join(script_dir, "../.."))
    check_script = os.path.join(repo_root, "scripts", "check-docs.sh")
    if not os.path.isfile(check_script):
        allow()

    dirty = subprocess.run(
        ["git", "-C", repo_root, "status", "--porcelain"],
        capture_output=True,
        text=True,
        check=False,
    )
    has_uncommitted = dirty.returncode == 0 and bool(dirty.stdout.strip())

    ahead_or_diverged = False
    head_res = subprocess.run(
        ["git", "-C", repo_root, "rev-parse", "HEAD"],
        capture_output=True,
        text=True,
        check=False,
    )
    orig_res = subprocess.run(
        ["git", "-C", repo_root, "rev-parse", "origin/main"],
        capture_output=True,
        text=True,
        check=False,
    )
    if head_res.returncode == 0 and orig_res.returncode == 0:
        ahead_or_diverged = head_res.stdout.strip() != orig_res.stdout.strip()

    if not has_uncommitted and not ahead_or_diverged:
        allow()

    res = subprocess.run(
        [check_script],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=False,
    )
    if res.returncode == 0:
        allow()

    output = (res.stderr or "") + ("\n" + res.stdout if res.stdout else "")
    reason = (
        "scripts/check-docs.sh found documentation/AGENTS.md drift:\n"
        + output.strip()
        + "\nPlease update the affected AGENTS.md / README.md and re-run ./scripts/check-docs.sh."
    )
    print(json.dumps({"decision": "continue", "reason": reason}))
except Exception:
    allow()
' "$SCRIPT_DIR"
