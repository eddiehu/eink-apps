#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"

BIND_IP=""
PORT="18765"
LABEL=""
ALLOWED_PEERS=()
PRIMARY_PEER=""
DEVICE_TARGET=""
APP_TARGET="auto"
NO_PROVISION=0
ROTATE_TOKEN=0
REPLACE_TARGETS=0

usage() {
  cat <<'EOF'
Usage: ./scripts/setup-adb-beam.sh [options]

Options:
  --bind <ip>             Tailscale IPv4 address to bind (default: auto-detect 100.64.0.0/10)
  --port <port>           TCP port to listen on (1024..65535, default: 18765)
  --label <name>          Optional target label shown on device (default: hostname -s)
  --allowed-peer <ip>     Restrict receiver to this Tailscale peer IP (repeatable)
  --primary-peer <ip>     Pin legacy adb-endpoint file to this Tailscale peer IP (all peers write peers/<ip>)
  --device <adb-target>   Specific ADB target to provision
  --app <auto|kompakt|helper>  Target Android app to provision (default: auto-detect installed)
  --replace               Replace existing device beam targets instead of adding/updating this host
  --no-provision          Skip provisioning Android device over ADB
  --rotate-token          Generate a new shared secret even if one already exists
  -h, --help              Show this help message
EOF
}

is_tailscale_ipv4() {
  local ip="$1"
  if [[ ! "$ip" =~ ^100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.[0-9]{1,3}\.[0-9]{1,3}$ ]]; then
    return 1
  fi
  local IFS='.'
  read -r o1 o2 o3 o4 <<< "$ip"
  for oct in "$o1" "$o2" "$o3" "$o4"; do
    if [ "${#oct}" -gt 1 ] && [[ "$oct" == 0* ]]; then
      return 1
    fi
    if [ "$oct" -gt 255 ]; then
      return 1
    fi
  done
  return 0
}

detect_tailscale_ip() {
  if command -v ip >/dev/null 2>&1; then
    local candidate
    while IFS= read -r line; do
      local iface cidr ip_only
      iface="$(awk '{print $2}' <<< "$line" | sed 's/:$//')"
      cidr="$(awk '{print $4}' <<< "$line")"
      ip_only="${cidr%%/*}"
      if [[ "$iface" == tailscale* || "$iface" == utun* ]] && is_tailscale_ipv4 "$ip_only"; then
        echo "$ip_only"
        return 0
      fi
    done < <(ip -4 -o addr show 2>/dev/null || true)
  fi
  return 1
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --bind)
      [ "$#" -ge 2 ] || { echo "Error: --bind requires an argument" >&2; exit 2; }
      BIND_IP="$2"
      shift 2
      ;;
    --port)
      [ "$#" -ge 2 ] || { echo "Error: --port requires an argument" >&2; exit 2; }
      PORT="$2"
      shift 2
      ;;
    --label)
      [ "$#" -ge 2 ] || { echo "Error: --label requires an argument" >&2; exit 2; }
      LABEL="$2"
      shift 2
      ;;
    --allowed-peer)
      [ "$#" -ge 2 ] || { echo "Error: --allowed-peer requires an argument" >&2; exit 2; }
      ALLOWED_PEERS+=("$2")
      shift 2
      ;;
    --primary-peer)
      [ "$#" -ge 2 ] || { echo "Error: --primary-peer requires an argument" >&2; exit 2; }
      PRIMARY_PEER="$2"
      shift 2
      ;;
    --device)
      [ "$#" -ge 2 ] || { echo "Error: --device requires an argument" >&2; exit 2; }
      DEVICE_TARGET="$2"
      shift 2
      ;;
    --app)
      [ "$#" -ge 2 ] || { echo "Error: --app requires an argument" >&2; exit 2; }
      APP_TARGET="$2"
      shift 2
      ;;
    --replace)
      REPLACE_TARGETS=1
      shift
      ;;
    --no-provision)
      NO_PROVISION=1
      shift
      ;;
    --rotate-token)
      ROTATE_TOKEN=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Error: Unknown option '$1'" >&2
      usage >&2
      exit 2
      ;;
  esac
done

if [[ ! "$PORT" =~ ^[1-9][0-9]{3,4}$ ]] || [ "$PORT" -lt 1024 ] || [ "$PORT" -gt 65535 ]; then
  echo "Error: --port must be an integer between 1024 and 65535 (got '$PORT')" >&2
  exit 2
fi

if [ -z "$BIND_IP" ]; then
  if ! BIND_IP="$(detect_tailscale_ip)"; then
    echo "Error: Could not auto-detect a Tailscale IPv4 address (100.64.0.0/10). Pass --bind <ip>." >&2
    exit 1
  fi
elif ! is_tailscale_ipv4 "$BIND_IP"; then
  echo "Error: --bind must be a canonical Tailscale IPv4 address in 100.64.0.0/10 (got '$BIND_IP')." >&2
  exit 2
fi

if [ "${#ALLOWED_PEERS[@]}" -gt 0 ]; then
  for peer in "${ALLOWED_PEERS[@]}"; do
    if ! is_tailscale_ipv4 "$peer"; then
      echo "Error: --allowed-peer must be a canonical Tailscale IPv4 address in 100.64.0.0/10 (got '$peer')." >&2
      exit 2
    fi
  done
fi

if [ -n "$PRIMARY_PEER" ] && ! is_tailscale_ipv4 "$PRIMARY_PEER"; then
  echo "Error: --primary-peer must be a canonical Tailscale IPv4 address in 100.64.0.0/10 (got '$PRIMARY_PEER')." >&2
  exit 2
fi

case "$APP_TARGET" in
  auto|kompakt|helper) ;;
  *)
    echo "Error: --app must be 'auto', 'kompakt', or 'helper' (got '$APP_TARGET')." >&2
    exit 2
    ;;
esac

CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/epod-kompakt"
CACHE_DIR="${XDG_CACHE_HOME:-$HOME/.cache}/epod-kompakt"
TOKEN_FILE="$CONFIG_DIR/beam-token"
OUTPUT_FILE="$CACHE_DIR/adb-endpoint"
SYSTEMD_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
UNIT_FILE="$SYSTEMD_DIR/epod-adb-beam.service"

for check_path in "$CONFIG_DIR" "$CACHE_DIR" "$TOKEN_FILE" "$OUTPUT_FILE"; do
  if [ -L "$check_path" ]; then
    echo "Error: Refusing to use symlink path '$check_path'." >&2
    exit 1
  fi
done

mkdir -p "$CONFIG_DIR" "$CACHE_DIR" "$SYSTEMD_DIR"
chmod 700 "$CONFIG_DIR" "$CACHE_DIR"

if [ ! -f "$TOKEN_FILE" ] || [ "$ROTATE_TOKEN" -eq 1 ]; then
  (
    umask 077
    tmp_token="$(mktemp "$CONFIG_DIR/.beam-token.XXXXXX")"
    chmod 600 "$tmp_token"
    python3 -c 'import secrets; print(secrets.token_hex(32))' > "$tmp_token"
    mv -f "$tmp_token" "$TOKEN_FILE"
  )
  chmod 600 "$TOKEN_FILE"
  echo "Generated 256-bit beam token at $TOKEN_FILE (mode 0600)."
else
  chmod 600 "$TOKEN_FILE"
  echo "Keeping existing beam token at $TOKEN_FILE (pass --rotate-token to replace)."
fi

if [ -z "$LABEL" ]; then
  LABEL="$(hostname -s 2>/dev/null || hostname 2>/dev/null || true)"
fi
# Restrict label to safe non-whitespace token characters for adb shell provisioning.
LABEL="$(printf '%s' "$LABEL" | tr -cd 'A-Za-z0-9._-' | cut -c1-24)"

# shellcheck source=scripts/adb-common.sh
source "$REPO_ROOT/scripts/adb-common.sh"
ADB_BIN="$(resolve_adb "$REPO_ROOT" || true)"

EXEC_CMD="/usr/bin/python3 \"$REPO_ROOT/scripts/adb-beam-receiver.py\" --bind $BIND_IP --port $PORT --token-file \"$TOKEN_FILE\" --output-file \"$OUTPUT_FILE\" --auto-connect"
if [ -n "$ADB_BIN" ]; then
  EXEC_CMD="$EXEC_CMD --adb-bin \"$ADB_BIN\""
fi
if [ "${#ALLOWED_PEERS[@]}" -gt 0 ]; then
  for peer in "${ALLOWED_PEERS[@]}"; do
    EXEC_CMD="$EXEC_CMD --allowed-peer $peer"
  done
fi
if [ -n "$PRIMARY_PEER" ]; then
  EXEC_CMD="$EXEC_CMD --primary-peer $PRIMARY_PEER"
fi

cat > "$UNIT_FILE" <<EOF
[Unit]
Description=ePod Kompakt Wireless ADB Beam Receiver
After=network-online.target tailscaled.service
StartLimitIntervalSec=0

[Service]
Type=simple
Environment=PYTHONUNBUFFERED=1
ExecStart=$EXEC_CMD
Restart=on-failure
RestartSec=5s

[Install]
WantedBy=default.target
EOF

echo "Installed systemd user service at $UNIT_FILE."
systemctl --user daemon-reload
systemctl --user enable epod-adb-beam.service
systemctl --user restart epod-adb-beam.service
echo "Enabled and restarted epod-adb-beam.service on ${BIND_IP}:${PORT}."

if [ "$NO_PROVISION" -eq 1 ]; then
  echo "Skipping Android device provisioning (--no-provision)."
  echo "When a device is connected over ADB, run: ./scripts/setup-adb-beam.sh --device <adb-target>"
  exit 0
fi

if [ -z "$ADB_BIN" ]; then
  echo "Note: adb binary not found; skipped Android device provisioning."
  exit 0
fi

provision_pkgs=()
detect_provision_pkgs() {
  local want="$1"
  if [ "$want" = "kompakt" ] || [ "$want" = "auto" ]; then
    if "$ADB_BIN" "${ADB_ARGS[@]}" shell pm path com.epod.utilities >/dev/null 2>&1; then
      provision_pkgs+=("com.epod.utilities")
    elif [ "$want" = "kompakt" ]; then
      echo "Error: com.epod.utilities is not installed on target device." >&2
      exit 1
    fi
  fi
  if [ "$want" = "helper" ] || [ "$want" = "auto" ]; then
    if "$ADB_BIN" "${ADB_ARGS[@]}" shell pm path com.eddiehu.adbbeam >/dev/null 2>&1; then
      provision_pkgs+=("com.eddiehu.adbbeam")
    elif [ "$want" = "helper" ]; then
      echo "Error: com.eddiehu.adbbeam is not installed on target device." >&2
      exit 1
    fi
  fi
}

if [ -n "$DEVICE_TARGET" ]; then
  connect_and_select_adb_target "$ADB_BIN" "$DEVICE_TARGET"
  detect_provision_pkgs "$APP_TARGET"
  if [ "${#provision_pkgs[@]}" -eq 0 ]; then
    echo "Error: Neither com.epod.utilities nor com.eddiehu.adbbeam is installed on target device." >&2
    exit 1
  fi
else
  connected_count="$("$ADB_BIN" devices | awk 'NR > 1 && $2 == "device" { count++ } END { print count + 0 }')"
  if [ "$connected_count" -eq 1 ]; then
    connect_and_select_adb_target "$ADB_BIN" ""
    detect_provision_pkgs "$APP_TARGET"
    if [ "${#provision_pkgs[@]}" -eq 0 ]; then
      echo "Note: Connected ADB device has neither com.epod.utilities nor com.eddiehu.adbbeam installed; skipped provisioning."
    fi
  elif [ "$connected_count" -gt 1 ]; then
    echo "Note: Multiple adb devices connected; pass --device <target> to provision."
  else
    echo "Note: No authorized adb device connected; skipped Android device provisioning."
  fi
fi

if [ "${#provision_pkgs[@]}" -gt 0 ]; then
  TOKEN="$(tr -d '\r\n' < "$TOKEN_FILE")"
  if [[ ! "$TOKEN" =~ ^[A-Za-z0-9_-]{32,128}$ ]]; then
    unset TOKEN
    echo "Error: Refusing to provision invalid token from '$TOKEN_FILE'." >&2
    exit 1
  fi
  label_arg=""
  if [ -n "$LABEL" ]; then
    label_arg=" --es label $LABEL"
  fi
  replace_arg=""
  if [ "$REPLACE_TARGETS" -eq 1 ]; then
    replace_arg=" --ez replace true"
  fi
  for pkg in "${provision_pkgs[@]}"; do
    auto_beam_arg=""
    if [ "$pkg" = "com.epod.utilities" ]; then
      auto_beam_arg=" --ez auto_beam true"
    fi
    broadcast_rc=0
    broadcast_out="$(
      printf 'am broadcast -n %s/.BeamConfigReceiver -a %s.ACTION_CONFIGURE_ADB_BEAM --es host %s --ei port %s --es token %s%s%s%s\n' \
        "$pkg" "$pkg" "$BIND_IP" "$PORT" "$TOKEN" "$label_arg" "$replace_arg" "$auto_beam_arg" \
        | "$ADB_BIN" "${ADB_ARGS[@]}" shell 2>&1
    )" || broadcast_rc=$?
    safe_out="${broadcast_out//"$TOKEN"/[REDACTED]}"
    if [ "$broadcast_rc" -ne 0 ]; then
      unset TOKEN
      echo "Error: Failed to send ADB Beam provisioning broadcast to $pkg (exit $broadcast_rc)." >&2
      echo "$safe_out" >&2
      exit 1
    fi
    if ! grep -Eq 'result=-1([^0-9]|$)' <<< "$safe_out"; then
      unset TOKEN
      echo "Error: $pkg rejected or did not acknowledge ADB Beam provisioning (expected result=-1)." >&2
      echo "$safe_out" >&2
      exit 1
    fi
    echo "Provisioned $pkg ADB Beam target (${LABEL:-$BIND_IP} @ ${BIND_IP}:${PORT}, replace=${REPLACE_TARGETS})."
  done
  unset TOKEN
fi
