#!/usr/bin/env python3
"""Tailscale-only HMAC-authenticated Wireless ADB endpoint receiver."""

import argparse
import collections
import hashlib
import hmac
import http.server
import ipaddress
import json
import os
import re
import shutil
import signal
import socket
import stat
import subprocess
import sys
import tempfile
import threading
import time

DEFAULT_PORT = 18765
ENDPOINT_PATH = "/v1/adb-endpoint"
TAILSCALE_NET = ipaddress.IPv4Network("100.64.0.0/10")
MAX_BODY_BYTES = 256
TIMESTAMP_SKEW_SEC = 60
NONCE_TTL_SEC = 2 * TIMESTAMP_SKEW_SEC + 10
MAX_NONCES = 256
RATE_WINDOW_SEC = 60
RATE_MAX_REQ = 10
AUTH_FAIL_MAX = 5
AUTH_LOCKOUT_SEC = 60
SOCKET_TIMEOUT_SEC = 3.0
ADB_TIMEOUT_SEC = 5
MAX_TRACKED_IPS = 1024

TOKEN_RE = re.compile(r"^[A-Za-z0-9_-]{32,128}$")
TIMESTAMP_RE = re.compile(r"^[0-9]{1,12}$")
NONCE_RE = re.compile(r"^[0-9a-f]{16,64}$")
SIG_RE = re.compile(r"^[0-9a-f]{64}$")
DIGITS_RE = re.compile(r"^[0-9]+$")
PORT_RE = re.compile(r"^[1-9][0-9]{0,4}$")


def parse_canonical_ipv4(value):
    if not isinstance(value, str) or not value:
        return None
    try:
        addr = ipaddress.IPv4Address(value)
    except ValueError:
        return None
    if str(addr) != value:
        return None
    return addr


def is_tailscale_ipv4(value):
    addr = parse_canonical_ipv4(value)
    return addr is not None and addr in TAILSCALE_NET


def is_allowed_ip(value, allow_loopback=False):
    if is_tailscale_ipv4(value):
        return True
    if allow_loopback and value == "127.0.0.1":
        return True
    return False


def detect_tailscale_ipv4():
    ip_bin = shutil.which("ip")
    if ip_bin:
        try:
            proc = subprocess.run(
                [ip_bin, "-4", "-o", "addr", "show"],
                capture_output=True,
                text=True,
                timeout=3,
                check=False,
            )
            if proc.returncode == 0:
                for line in proc.stdout.splitlines():
                    parts = line.split()
                    if len(parts) < 4:
                        continue
                    iface = parts[1].rstrip(":")
                    if not (iface.startswith("tailscale") or iface.startswith("utun")):
                        continue
                    ip_candidate = parts[3].split("/", 1)[0]
                    if is_tailscale_ipv4(ip_candidate):
                        return ip_candidate
        except (OSError, subprocess.SubprocessError):
            pass

    ifconfig_bin = shutil.which("ifconfig")
    if ifconfig_bin:
        try:
            proc = subprocess.run(
                [ifconfig_bin],
                capture_output=True,
                text=True,
                timeout=3,
                check=False,
            )
            if proc.returncode == 0:
                current_iface = ""
                for line in proc.stdout.splitlines():
                    if line and not line[0].isspace():
                        current_iface = line.split(":", 1)[0].split()[0]
                    elif current_iface.startswith("tailscale") or current_iface.startswith("utun"):
                        m = re.search(r"\binet\s+([0-9]+\.[0-9]+\.[0-9]+\.[0-9]+)\b", line)
                        if m and is_tailscale_ipv4(m.group(1)):
                            return m.group(1)
        except (OSError, subprocess.SubprocessError):
            pass

    return None


def resolve_adb_binary(explicit_path):
    if explicit_path:
        expanded = os.path.expanduser(explicit_path)
        if os.path.isfile(expanded) and os.access(expanded, os.X_OK):
            return expanded
        return None
    found = shutil.which("adb")
    if found:
        return found
    for env_var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        root = os.environ.get(env_var, "")
        if root:
            candidate = os.path.join(root, "platform-tools", "adb")
            if os.path.isfile(candidate) and os.access(candidate, os.X_OK):
                return candidate
    home_candidate = os.path.expanduser("~/Android/Sdk/platform-tools/adb")
    if os.path.isfile(home_candidate) and os.access(home_candidate, os.X_OK):
        return home_candidate
    tmp_candidate = "/tmp/android-toolchain/android-sdk/platform-tools/adb"
    try:
        st = os.lstat(tmp_candidate)
        if (
            stat.S_ISREG(st.st_mode)
            and st.st_uid == os.getuid()
            and (stat.S_IMODE(st.st_mode) & 0o022) == 0
            and os.access(tmp_candidate, os.X_OK)
        ):
            return tmp_candidate
    except OSError:
        pass
    return None


def load_token(token_file):
    path = os.path.expanduser(token_file)
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(path, flags)
    except OSError as exc:
        raise ValueError(f"Unable to open token file '{path}': {exc}") from exc
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode):
            raise ValueError(f"Token file '{path}' must be a regular file")
        if st.st_uid != os.getuid():
            raise ValueError(f"Token file '{path}' must be owned by current user")
        mode = stat.S_IMODE(st.st_mode)
        if mode & 0o077 != 0:
            raise ValueError(
                f"Refusing insecure token file permissions ({oct(mode)}) on '{path}'; run chmod 600"
            )
        with os.fdopen(fd, "r", encoding="utf-8") as fh:
            fd = -1
            token = fh.read().strip()
    finally:
        if fd >= 0:
            os.close(fd)
    if not TOKEN_RE.match(token):
        raise ValueError(
            f"Invalid token in '{path}': expected 32..128 characters matching [A-Za-z0-9_-]"
        )
    return token


def ensure_private_dir(dir_path):
    dir_path = os.path.abspath(os.path.expanduser(dir_path))
    try:
        st = os.lstat(dir_path)
    except FileNotFoundError:
        os.makedirs(dir_path, mode=0o700, exist_ok=True)
        st = os.lstat(dir_path)
    if stat.S_ISLNK(st.st_mode):
        raise OSError(f"Refusing to write into symlink directory '{dir_path}'")
    if not stat.S_ISDIR(st.st_mode):
        raise OSError(f"Parent path '{dir_path}' is not a directory")
    try:
        if st.st_uid == os.getuid() and not (st.st_mode & stat.S_ISVTX):
            os.chmod(dir_path, 0o700)
    except OSError:
        pass
    return dir_path


def atomic_write_private(target_path, data_bytes):
    target_path = os.path.abspath(os.path.expanduser(target_path))
    parent_dir = ensure_private_dir(os.path.dirname(target_path))

    fd, tmp_path = tempfile.mkstemp(prefix=".beam-tmp-", dir=parent_dir)
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "wb") as fh:
            fd = -1
            fh.write(data_bytes)
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(tmp_path, target_path)
    except Exception:
        if fd >= 0:
            try:
                os.close(fd)
            except OSError:
                pass
        try:
            os.unlink(tmp_path)
        except OSError:
            pass
        raise


def parse_endpoint(endpoint):
    if not isinstance(endpoint, str) or ":" not in endpoint:
        return None
    parts = endpoint.split(":")
    if len(parts) != 2:
        return None
    ip_str, port_str = parts
    if not is_tailscale_ipv4(ip_str):
        return None
    if not PORT_RE.match(port_str):
        return None
    port = int(port_str)
    if port < 1 or port > 65535:
        return None
    return ip_str, port


def compute_signature_hex(token, ts_str, nonce, body_text):
    msg = f"{ts_str}\n{nonce}\n{body_text}".encode("utf-8")
    return hmac.new(token.encode("utf-8"), msg, hashlib.sha256).hexdigest()


class ReceiverContext:
    def __init__(
        self,
        token,
        output_file,
        allowed_peers,
        auto_connect,
        adb_bin,
        allow_loopback,
        allow_endpoint_mismatch,
        primary_peer=None,
        clock=time.time,
    ):
        self.token = token
        self.output_file = os.path.abspath(os.path.expanduser(output_file))
        output_dir = os.path.dirname(self.output_file)
        self.json_output_file = os.path.join(output_dir, "adb-endpoint.json")
        self.peers_dir = os.path.join(output_dir, "peers")
        self.endpoints_index_file = os.path.join(output_dir, "adb-endpoints.json")
        self.allowed_peers = set(allowed_peers)
        self.primary_peer = primary_peer
        self.auto_connect = bool(auto_connect)
        self.adb_bin = adb_bin
        self.allow_loopback = bool(allow_loopback)
        self.allow_endpoint_mismatch = bool(allow_endpoint_mismatch)
        self.clock = clock

        self._state_lock = threading.Lock()
        self._req_times = {}
        self._auth_fails = {}
        self._locked_until = {}
        self._nonces = collections.OrderedDict()
        self._adb_lock = threading.Lock()

    def is_peer_authorized(self, client_ip):
        if not is_allowed_ip(client_ip, allow_loopback=self.allow_loopback):
            return False
        if self.allowed_peers and client_ip not in self.allowed_peers:
            return False
        return True

    def check_rate_limit(self, client_ip):
        now = self.clock()
        with self._state_lock:
            self._prune_ip_tables_locked(now)
            if now < self._locked_until.get(client_ip, 0):
                return False
            times = self._req_times.setdefault(client_ip, collections.deque())
            cutoff = now - RATE_WINDOW_SEC
            while times and times[0] <= cutoff:
                times.popleft()
            if len(times) >= RATE_MAX_REQ:
                return False
            times.append(now)
            return True

    def record_auth_failure(self, client_ip):
        now = self.clock()
        with self._state_lock:
            fails = self._auth_fails.setdefault(client_ip, collections.deque())
            cutoff = now - RATE_WINDOW_SEC
            while fails and fails[0] <= cutoff:
                fails.popleft()
            fails.append(now)
            if len(fails) >= AUTH_FAIL_MAX:
                self._locked_until[client_ip] = now + AUTH_LOCKOUT_SEC
                fails.clear()

    def consume_nonce(self, nonce):
        now = self.clock()
        with self._state_lock:
            expired = [k for k, exp in self._nonces.items() if exp <= now]
            for k in expired:
                del self._nonces[k]
            if nonce in self._nonces:
                return False
            while len(self._nonces) >= MAX_NONCES:
                self._nonces.popitem(last=False)
            self._nonces[nonce] = now + NONCE_TTL_SEC
            return True

    def _prune_ip_tables_locked(self, now):
        if len(self._req_times) <= MAX_TRACKED_IPS:
            return
        cutoff = now - RATE_WINDOW_SEC
        stale = [
            ip
            for ip, times in self._req_times.items()
            if (not times or times[-1] <= cutoff) and self._locked_until.get(ip, 0) <= now
        ]
        for ip in stale:
            self._req_times.pop(ip, None)
            self._auth_fails.pop(ip, None)
            self._locked_until.pop(ip, None)

    def _read_endpoints_index_locked(self):
        try:
            st = os.lstat(self.endpoints_index_file)
            if not stat.S_ISREG(st.st_mode):
                return {}
            with open(self.endpoints_index_file, "r", encoding="utf-8") as fh:
                data = json.load(fh)
            if isinstance(data, dict):
                return data
        except (OSError, ValueError):
            pass
        return {}

    def handle_valid_endpoint(self, endpoint, endpoint_ip):
        now = int(self.clock())
        adb_connected = False
        adb_output = ""
        write_legacy = self.primary_peer is None or endpoint_ip == self.primary_peer
        peer_endpoint_file = os.path.join(self.peers_dir, f"{endpoint_ip}.endpoint")
        peer_json_file = os.path.join(self.peers_dir, f"{endpoint_ip}.json")
        with self._adb_lock:
            ensure_private_dir(os.path.dirname(self.output_file))
            ensure_private_dir(self.peers_dir)
            atomic_write_private(peer_endpoint_file, f"{endpoint}\n".encode("utf-8"))
            if write_legacy:
                atomic_write_private(self.output_file, f"{endpoint}\n".encode("utf-8"))
            if self.auto_connect and self.adb_bin:
                adb_connected, adb_output = self._run_adb_connect(endpoint, endpoint_ip)
            elif self.auto_connect and not self.adb_bin:
                adb_output = "adb binary not found"

            meta = {
                "endpoint": endpoint,
                "peer_ip": endpoint_ip,
                "received_at": now,
                "adb_connected": adb_connected,
                "adb_output": adb_output,
            }
            meta_bytes = (json.dumps(meta, separators=(",", ":")) + "\n").encode("utf-8")
            atomic_write_private(peer_json_file, meta_bytes)
            if write_legacy:
                atomic_write_private(self.json_output_file, meta_bytes)

            index = self._read_endpoints_index_locked()
            index[endpoint_ip] = meta
            index_bytes = (json.dumps(index, separators=(",", ":"), sort_keys=True) + "\n").encode(
                "utf-8"
            )
            atomic_write_private(self.endpoints_index_file, index_bytes)
        return adb_connected

    def _run_adb_connect(self, endpoint, endpoint_ip):
        prefix = f"{endpoint_ip}:"
        try:
            devices_proc = subprocess.run(
                [self.adb_bin, "devices"],
                capture_output=True,
                text=True,
                timeout=ADB_TIMEOUT_SEC,
                check=False,
            )
            if devices_proc.returncode == 0:
                for line in devices_proc.stdout.splitlines()[1:]:
                    parts = line.split()
                    if (
                        len(parts) >= 2
                        and parts[1] == "offline"
                        and parts[0].startswith(prefix)
                        and parts[0] != endpoint
                    ):
                        subprocess.run(
                            [self.adb_bin, "disconnect", parts[0]],
                            capture_output=True,
                            text=True,
                            timeout=ADB_TIMEOUT_SEC,
                            check=False,
                        )

            connect_proc = subprocess.run(
                [self.adb_bin, "connect", endpoint],
                capture_output=True,
                text=True,
                timeout=ADB_TIMEOUT_SEC,
                check=False,
            )
            raw_out = (connect_proc.stdout or "") + (
                ("\n" + connect_proc.stderr) if connect_proc.stderr else ""
            )
            adb_output = raw_out.strip()[:512]

            verify_proc = subprocess.run(
                [self.adb_bin, "devices"],
                capture_output=True,
                text=True,
                timeout=ADB_TIMEOUT_SEC,
                check=False,
            )
            connected = False
            if verify_proc.returncode == 0:
                for line in verify_proc.stdout.splitlines()[1:]:
                    parts = line.split()
                    if len(parts) >= 2 and parts[0] == endpoint and parts[1] == "device":
                        connected = True
                        break
            return connected, adb_output
        except subprocess.TimeoutExpired:
            return False, "adb command timed out"
        except OSError as exc:
            return False, f"adb execution failed: {exc}"


class BeamHTTPServer(http.server.ThreadingHTTPServer):
    address_family = socket.AF_INET
    allow_reuse_address = True
    daemon_threads = True
    request_queue_size = 8

    def __init__(self, server_address, context):
        self.beam_context = context
        super().__init__(server_address, BeamRequestHandler)


class BeamRequestHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "epod-adb-beam/1"
    sys_version = ""

    def setup(self):
        self.request.settimeout(SOCKET_TIMEOUT_SEC)
        super().setup()

    def log_message(self, fmt, *args):
        # Never log headers, request bodies, or tokens.
        pass

    def _send_json(self, status, payload, extra_headers=None):
        body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        if extra_headers:
            for key, value in extra_headers.items():
                self.send_header(key, value)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)
        self.close_connection = True

    def _check_gate_and_route(self):
        ctx = self.server.beam_context
        client_ip = self.client_address[0]

        if not ctx.is_peer_authorized(client_ip):
            self._send_json(403, {"ok": False, "error": "forbidden_peer"})
            return None

        if not ctx.check_rate_limit(client_ip):
            self._send_json(429, {"ok": False, "error": "rate_limited"})
            return None

        if self.path != ENDPOINT_PATH:
            self._send_json(404, {"ok": False, "error": "not_found"})
            return None

        if self.command != "POST":
            self._send_json(
                405,
                {"ok": False, "error": "method_not_allowed"},
                extra_headers={"Allow": "POST"},
            )
            return None

        return client_ip

    def handle_one_request(self):
        self.close_connection = True
        try:
            self.raw_requestline = self.rfile.readline(65537)
            if len(self.raw_requestline) > 65536:
                self.requestline = ""
                self.request_version = ""
                self.command = ""
                self._send_json(414, {"ok": False, "error": "uri_too_long"})
                self.wfile.flush()
                return
            if not self.raw_requestline:
                return
            if not self.parse_request():
                return
            if self.command == "POST":
                self.do_POST()
            else:
                self._check_gate_and_route()
            self.wfile.flush()
        except (OSError, socket.timeout):
            return
        finally:
            self.close_connection = True

    def _handle_non_post(self):
        self._check_gate_and_route()

    do_GET = _handle_non_post
    do_PUT = _handle_non_post
    do_DELETE = _handle_non_post
    do_HEAD = _handle_non_post
    do_OPTIONS = _handle_non_post
    do_PATCH = _handle_non_post

    def do_POST(self):
        client_ip = self._check_gate_and_route()
        if client_ip is None:
            return

        ctx = self.server.beam_context

        if self.headers.get_all("Transfer-Encoding"):
            self._send_json(400, {"ok": False, "error": "unsupported_transfer_encoding"})
            return

        cl_values = self.headers.get_all("Content-Length") or []
        if len(cl_values) != 1 or not DIGITS_RE.match(cl_values[0].strip()):
            self._send_json(400, {"ok": False, "error": "invalid_content_length"})
            return
        content_len = int(cl_values[0].strip())
        if content_len <= 0:
            self._send_json(400, {"ok": False, "error": "empty_body"})
            return
        if content_len > MAX_BODY_BYTES:
            self._send_json(413, {"ok": False, "error": "payload_too_large"})
            return

        try:
            raw_body = self.rfile.read(content_len)
        except (OSError, socket.timeout):
            self._send_json(400, {"ok": False, "error": "read_failed"})
            return
        if len(raw_body) != content_len:
            self._send_json(400, {"ok": False, "error": "truncated_body"})
            return

        try:
            body_text = raw_body.decode("utf-8")
        except UnicodeDecodeError:
            self._send_json(400, {"ok": False, "error": "invalid_utf8"})
            return

        ts_values = self.headers.get_all("X-Beam-Timestamp") or []
        nonce_values = self.headers.get_all("X-Beam-Nonce") or []
        sig_values = self.headers.get_all("X-Beam-Signature") or []
        if len(ts_values) != 1 or len(nonce_values) != 1 or len(sig_values) != 1:
            ctx.record_auth_failure(client_ip)
            self._send_json(401, {"ok": False, "error": "unauthorized"})
            return
        ts_raw = ts_values[0].strip()
        nonce = nonce_values[0].strip()
        sig = sig_values[0].strip()

        if (
            not TIMESTAMP_RE.match(ts_raw)
            or not NONCE_RE.match(nonce)
            or not SIG_RE.match(sig)
        ):
            ctx.record_auth_failure(client_ip)
            self._send_json(401, {"ok": False, "error": "unauthorized"})
            return

        now = ctx.clock()
        ts_val = int(ts_raw)
        if abs(now - ts_val) > TIMESTAMP_SKEW_SEC:
            ctx.record_auth_failure(client_ip)
            self._send_json(401, {"ok": False, "error": "unauthorized"})
            return

        expected_sig = compute_signature_hex(ctx.token, ts_raw, nonce, body_text)
        if not hmac.compare_digest(expected_sig, sig):
            ctx.record_auth_failure(client_ip)
            self._send_json(401, {"ok": False, "error": "unauthorized"})
            return

        # HMAC is verified; now enforce bounded nonce replay cache.
        if not ctx.consume_nonce(nonce):
            ctx.record_auth_failure(client_ip)
            self._send_json(401, {"ok": False, "error": "unauthorized"})
            return

        try:
            parsed = json.loads(body_text)
        except ValueError:
            self._send_json(400, {"ok": False, "error": "invalid_json"})
            return

        if not isinstance(parsed, dict) or "endpoint" not in parsed:
            self._send_json(400, {"ok": False, "error": "missing_endpoint"})
            return

        endpoint = parsed.get("endpoint")
        ep_parts = parse_endpoint(endpoint)
        if ep_parts is None:
            self._send_json(400, {"ok": False, "error": "invalid_endpoint"})
            return
        endpoint_ip, _endpoint_port = ep_parts

        if not ctx.allow_endpoint_mismatch and endpoint_ip != client_ip:
            self._send_json(403, {"ok": False, "error": "endpoint_peer_mismatch"})
            return

        try:
            adb_connected = ctx.handle_valid_endpoint(endpoint, endpoint_ip)
        except OSError:
            self._send_json(500, {"ok": False, "error": "write_failed"})
            return

        self._send_json(
            200,
            {"ok": True, "endpoint": endpoint, "adb_connected": adb_connected},
        )


def build_arg_parser():
    parser = argparse.ArgumentParser(
        description="Tailscale-only Wireless ADB endpoint beam receiver"
    )
    parser.add_argument(
        "--bind",
        default="auto",
        help="Tailscale IPv4 address to bind, or 'auto' (default: auto)",
    )
    parser.add_argument(
        "--port",
        type=int,
        default=DEFAULT_PORT,
        help=f"TCP port to listen on (1024..65535, default: {DEFAULT_PORT})",
    )
    parser.add_argument(
        "--token-file",
        default="~/.config/epod-kompakt/beam-token",
        help="Path to 0600 shared secret token file",
    )
    parser.add_argument(
        "--output-file",
        default="~/.cache/epod-kompakt/adb-endpoint",
        help="Path to write latest beamed ip:port endpoint",
    )
    parser.add_argument(
        "--allowed-peer",
        action="append",
        default=[],
        help="Optional repeatable Tailscale peer IPv4 allowlist",
    )
    parser.add_argument(
        "--primary-peer",
        default=None,
        help="Optional Tailscale peer IPv4 that owns legacy --output-file (all peers still write peers/<ip>)",
    )
    parser.add_argument(
        "--auto-connect",
        action="store_true",
        help="Automatically run adb connect on received endpoints",
    )
    parser.add_argument(
        "--adb-bin",
        default=None,
        help="Optional explicit path to adb binary",
    )
    parser.add_argument(
        "--allow-loopback",
        action="store_true",
        help="Test-only: allow binding/accepting 127.0.0.1",
    )
    parser.add_argument(
        "--allow-endpoint-mismatch",
        action="store_true",
        help="Test-only: allow payload endpoint IP to differ from peer IP",
    )
    return parser


def main(argv=None):
    parser = build_arg_parser()
    args = parser.parse_args(argv)

    if args.port < 1024 or args.port > 65535:
        print(f"Error: --port must be between 1024 and 65535 (got {args.port})", file=sys.stderr)
        return 2

    if args.bind == "auto":
        bind_ip = detect_tailscale_ipv4()
        if not bind_ip:
            print(
                "Error: Could not auto-detect a Tailscale IPv4 address (100.64.0.0/10).",
                file=sys.stderr,
            )
            return 2
    else:
        bind_ip = args.bind
        if not is_allowed_ip(bind_ip, allow_loopback=args.allow_loopback):
            print(
                f"Error: Refusing to bind non-Tailscale address '{bind_ip}'.",
                file=sys.stderr,
            )
            return 2

    validated_peers = []
    for peer in args.allowed_peer:
        if not is_allowed_ip(peer, allow_loopback=args.allow_loopback):
            print(
                f"Error: Invalid --allowed-peer address '{peer}' (must be Tailscale IPv4).",
                file=sys.stderr,
            )
            return 2
        validated_peers.append(peer)

    primary_peer = args.primary_peer
    if primary_peer is not None and not is_allowed_ip(
        primary_peer, allow_loopback=args.allow_loopback
    ):
        print(
            f"Error: Invalid --primary-peer address '{primary_peer}' (must be Tailscale IPv4).",
            file=sys.stderr,
        )
        return 2

    try:
        token = load_token(args.token_file)
    except ValueError as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 2

    adb_bin = resolve_adb_binary(args.adb_bin) if args.auto_connect else None
    if args.auto_connect and not adb_bin:
        print("Warning: --auto-connect enabled but adb binary not found.", file=sys.stderr)

    context = ReceiverContext(
        token=token,
        output_file=args.output_file,
        allowed_peers=validated_peers,
        auto_connect=args.auto_connect,
        adb_bin=adb_bin,
        allow_loopback=args.allow_loopback,
        allow_endpoint_mismatch=args.allow_endpoint_mismatch,
        primary_peer=primary_peer,
    )

    server = BeamHTTPServer((bind_ip, args.port), context)

    def _shutdown_handler(signum, _frame):
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, _shutdown_handler)
    signal.signal(signal.SIGINT, _shutdown_handler)

    print(
        f"epod-adb-beam listening on {bind_ip}:{args.port} (auto_connect={args.auto_connect})",
        flush=True,
    )
    try:
        server.serve_forever()
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
