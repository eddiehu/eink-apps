#!/usr/bin/env python3
"""Security, protocol, and Java->Python E2E tests for scripts/adb-beam-receiver.py."""

import hashlib
import hmac
import http.client
import importlib.util
import json
import os
import secrets
import shutil
import socket
import stat
import subprocess
import sys
import tempfile
import time
import unittest

sys.dont_write_bytecode = True

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RECEIVER_SCRIPT = os.path.join(REPO_ROOT, "scripts", "adb-beam-receiver.py")
JAVA_SRC_DIR = os.path.join(REPO_ROOT, "kompakt-utilities", "src", "com", "epod", "utilities")
VALID_TOKEN = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"


def pick_free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def sign(token, ts_str, nonce, body_text):
    msg = f"{ts_str}\n{nonce}\n{body_text}".encode("utf-8")
    return hmac.new(token.encode("utf-8"), msg, hashlib.sha256).hexdigest()


def wait_for_port(port, proc, timeout=5.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if proc.poll() is not None:
            out, err = proc.communicate()
            raise RuntimeError(
                f"Receiver exited early (rc={proc.returncode}): stdout={out!r} stderr={err!r}"
            )
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.2):
                return
        except OSError:
            time.sleep(0.05)
    raise RuntimeError(f"Timed out waiting for port {port}")


def find_javac_and_java():
    candidates = []
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidates.append(java_home)
    candidates.extend([
        "/home/deck/.local/jdks/temurin-21",
        "/tmp/android-toolchain/jdk17",
    ])
    for home in candidates:
        javac = os.path.join(home, "bin", "javac")
        java = os.path.join(home, "bin", "java")
        if os.path.isfile(javac) and os.access(javac, os.X_OK) and os.path.isfile(java):
            return javac, java
    javac = shutil.which("javac")
    java = shutil.which("java")
    if javac and java:
        return javac, java
    return None, None


def create_mock_adb(directory, log_path, state_path, initial_devices=""):
    adb_path = os.path.join(directory, "mock-adb")
    with open(state_path, "w", encoding="utf-8") as fh:
        fh.write(initial_devices)
    script = f"""#!/usr/bin/env python3
import sys

log_path = {log_path!r}
state_path = {state_path!r}
args = sys.argv[1:]

with open(log_path, "a", encoding="utf-8") as lf:
    lf.write(" ".join(args) + "\\n")

with open(state_path, "r", encoding="utf-8") as sf:
    lines = [l.strip() for l in sf.read().splitlines() if l.strip()]

if args == ["devices"]:
    print("List of devices attached")
    for l in lines:
        print(l)
    sys.exit(0)

if len(args) == 2 and args[0] == "disconnect":
    target = args[1]
    lines = [l for l in lines if not l.startswith(target + "\\t") and not l.startswith(target + " ")]
    with open(state_path, "w", encoding="utf-8") as sf:
        sf.write("\\n".join(lines) + ("\\n" if lines else ""))
    print(f"disconnected {{target}}")
    sys.exit(0)

if len(args) == 2 and args[0] == "connect":
    target = args[1]
    lines = [l for l in lines if not l.startswith(target + "\\t") and not l.startswith(target + " ")]
    lines.append(f"{{target}}\\tdevice")
    with open(state_path, "w", encoding="utf-8") as sf:
        sf.write("\\n".join(lines) + "\\n")
    print(f"connected to {{target}}")
    sys.exit(0)

print("unsupported args", args, file=sys.stderr)
sys.exit(1)
"""
    with open(adb_path, "w", encoding="utf-8") as fh:
        fh.write(script)
    os.chmod(adb_path, 0o700)
    return adb_path


class ReceiverProcess:
    def __init__(self, tmpdir, extra_args=None, token_mode=0o600, auto_connect=False, mock_adb=None):
        self.tmpdir = tmpdir
        self.port = pick_free_port()
        self.token_file = os.path.join(tmpdir, "beam-token")
        self.out_dir = os.path.join(tmpdir, "cache-out")
        self.output_file = os.path.join(self.out_dir, "adb-endpoint")
        with open(self.token_file, "w", encoding="utf-8") as fh:
            fh.write(VALID_TOKEN + "\n")
        os.chmod(self.token_file, token_mode)

        cmd = [
            sys.executable,
            RECEIVER_SCRIPT,
            "--bind", "127.0.0.1",
            "--port", str(self.port),
            "--token-file", self.token_file,
            "--output-file", self.output_file,
            "--allow-loopback",
        ]
        if auto_connect:
            cmd.append("--auto-connect")
        if mock_adb:
            cmd.extend(["--adb-bin", mock_adb])
        if extra_args:
            cmd.extend(extra_args)
        self.cmd = cmd
        self.proc = None

    def start(self):
        self.proc = subprocess.Popen(
            self.cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        wait_for_port(self.port, self.proc)
        return self

    def stop(self):
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=3)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait(timeout=3)
        if self.proc:
            if self.proc.stdout:
                self.proc.stdout.close()
            if self.proc.stderr:
                self.proc.stderr.close()

    def __enter__(self):
        return self.start()

    def __exit__(self, exc_type, exc, tb):
        self.stop()


def send_beam_request(port, body_text, token=VALID_TOKEN, ts=None, nonce=None, sig=None,
                      path="/v1/adb-endpoint", method="POST", raw_headers=None):
    if ts is None:
        ts = str(int(time.time()))
    if nonce is None:
        nonce = secrets.token_hex(16)
    if sig is None:
        sig = sign(token, str(ts), nonce, body_text)
    headers = {
        "Content-Type": "application/json",
        "X-Beam-Timestamp": str(ts),
        "X-Beam-Nonce": nonce,
        "X-Beam-Signature": sig,
        "Connection": "close",
    }
    if raw_headers:
        headers.update(raw_headers)
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        conn.request(method, path, body=body_text.encode("utf-8"), headers=headers)
        resp = conn.getresponse()
        data = resp.read().decode("utf-8")
        return resp.status, data, nonce, str(ts)
    finally:
        conn.close()


class AdbBeamReceiverTests(unittest.TestCase):
    def test_refuses_insecure_token_file_permissions(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            token_file = os.path.join(tmpdir, "beam-token")
            with open(token_file, "w", encoding="utf-8") as fh:
                fh.write(VALID_TOKEN + "\n")
            os.chmod(token_file, 0o644)
            proc = subprocess.run(
                [
                    sys.executable,
                    RECEIVER_SCRIPT,
                    "--bind", "127.0.0.1",
                    "--port", str(pick_free_port()),
                    "--token-file", token_file,
                    "--output-file", os.path.join(tmpdir, "adb-endpoint"),
                    "--allow-loopback",
                ],
                capture_output=True,
                text=True,
                timeout=5,
                check=False,
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("insecure token file permissions", proc.stderr.lower())
            self.assertNotIn(VALID_TOKEN, proc.stderr)
            self.assertNotIn(VALID_TOKEN, proc.stdout)

    def test_refuses_non_tailscale_bind_without_loopback_flag(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            token_file = os.path.join(tmpdir, "beam-token")
            with open(token_file, "w", encoding="utf-8") as fh:
                fh.write(VALID_TOKEN + "\n")
            os.chmod(token_file, 0o600)
            for bad_bind in ("0.0.0.0", "127.0.0.1", "192.168.1.5", "::"):
                proc = subprocess.run(
                    [
                        sys.executable,
                        RECEIVER_SCRIPT,
                        "--bind", bad_bind,
                        "--port", str(pick_free_port()),
                        "--token-file", token_file,
                        "--output-file", os.path.join(tmpdir, "adb-endpoint"),
                    ],
                    capture_output=True,
                    text=True,
                    timeout=5,
                    check=False,
                )
                self.assertNotEqual(proc.returncode, 0, f"should refuse bind {bad_bind}")

    def test_valid_beam_atomic_write_and_adb_autoconnect_cleanup(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            adb_log = os.path.join(tmpdir, "adb.log")
            adb_state = os.path.join(tmpdir, "adb.state")
            initial = (
                "100.64.0.5:31111\toffline\n"
                "100.64.0.99:32222\toffline\n"
            )
            mock_adb = create_mock_adb(tmpdir, adb_log, adb_state, initial_devices=initial)

            with ReceiverProcess(
                tmpdir,
                extra_args=["--allow-endpoint-mismatch"],
                auto_connect=True,
                mock_adb=mock_adb,
            ) as srv:
                body = json.dumps({"endpoint": "100.64.0.5:38921"}, separators=(",", ":"))
                status, data, _, _ = send_beam_request(srv.port, body)
                self.assertEqual(status, 200)
                parsed = json.loads(data)
                self.assertEqual(parsed, {
                    "ok": True,
                    "endpoint": "100.64.0.5:38921",
                    "adb_connected": True,
                })

                # Check atomic endpoint file + 0600 permissions + 0700 parent dir
                self.assertEqual(stat.S_IMODE(os.stat(srv.out_dir).st_mode), 0o700)
                self.assertEqual(stat.S_IMODE(os.stat(srv.output_file).st_mode), 0o600)
                with open(srv.output_file, "r", encoding="utf-8") as fh:
                    self.assertEqual(fh.read(), "100.64.0.5:38921\n")

                # Check sibling adb-endpoint.json
                meta_path = os.path.join(srv.out_dir, "adb-endpoint.json")
                self.assertEqual(stat.S_IMODE(os.stat(meta_path).st_mode), 0o600)
                with open(meta_path, "r", encoding="utf-8") as fh:
                    meta = json.load(fh)
                self.assertEqual(meta["endpoint"], "100.64.0.5:38921")
                self.assertTrue(meta["adb_connected"])
                self.assertIn("connected to 100.64.0.5:38921", meta["adb_output"])

                # Verify stale offline entry for SAME IP was disconnected, other IP untouched
                with open(adb_log, "r", encoding="utf-8") as fh:
                    cmds = fh.read().splitlines()
                self.assertIn("disconnect 100.64.0.5:31111", cmds)
                self.assertNotIn("disconnect 100.64.0.99:32222", cmds)
                self.assertIn("connect 100.64.0.5:38921", cmds)

    def test_invalid_sig_does_not_pollute_nonce_and_replay_rejected(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            with ReceiverProcess(tmpdir, extra_args=["--allow-endpoint-mismatch"]) as srv:
                body = json.dumps({"endpoint": "100.64.0.5:38921"}, separators=(",", ":"))
                fixed_nonce = secrets.token_hex(16)
                ts = str(int(time.time()))

                # 1. Bad signature with fixed_nonce -> 401
                status, _, _, _ = send_beam_request(
                    srv.port, body, ts=ts, nonce=fixed_nonce, sig="0" * 64
                )
                self.assertEqual(status, 401)

                # 2. Valid signature with the SAME fixed_nonce must STILL succeed (no nonce pollution)
                status, _, _, _ = send_beam_request(
                    srv.port, body, ts=ts, nonce=fixed_nonce
                )
                self.assertEqual(status, 200)

                # 3. Replay of same valid request/nonce -> 401
                status, _, _, _ = send_beam_request(
                    srv.port, body, ts=ts, nonce=fixed_nonce
                )
                self.assertEqual(status, 401)

    def test_timestamp_skew_rejected(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            with ReceiverProcess(tmpdir, extra_args=["--allow-endpoint-mismatch"]) as srv:
                body = json.dumps({"endpoint": "100.64.0.5:38921"}, separators=(",", ":"))
                stale_ts = str(int(time.time()) - 120)
                future_ts = str(int(time.time()) + 120)

                s1, _, _, _ = send_beam_request(srv.port, body, ts=stale_ts)
                s2, _, _, _ = send_beam_request(srv.port, body, ts=future_ts)
                self.assertEqual(s1, 401)
                self.assertEqual(s2, 401)

    def test_oversized_body_wrong_path_and_wrong_method(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            with ReceiverProcess(tmpdir, extra_args=["--allow-endpoint-mismatch"]) as srv:
                # Oversized > 256 bytes -> 413
                big_body = json.dumps({"endpoint": "100.64.0.5:38921", "pad": "x" * 300})
                s_big, _, _, _ = send_beam_request(srv.port, big_body)
                self.assertEqual(s_big, 413)

                # Wrong path -> 404
                body = json.dumps({"endpoint": "100.64.0.5:38921"})
                s_404, _, _, _ = send_beam_request(srv.port, body, path="/v1/other")
                self.assertEqual(s_404, 404)

                # Wrong method -> 405
                s_405, _, _, _ = send_beam_request(srv.port, "", method="GET")
                self.assertEqual(s_405, 405)

    def test_invalid_endpoint_payloads_return_400(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            with ReceiverProcess(tmpdir, extra_args=["--allow-endpoint-mismatch"]) as srv:
                bad_endpoints = [
                    "192.168.1.5:38921",
                    "100.63.255.255:38921",
                    "100.128.0.0:38921",
                    "100.064.0.5:38921",
                    "100.64.0.5:0",
                    "100.64.0.5:70000",
                    "100.64.0.5:05555",
                    "not-an-endpoint",
                ]
                for ep in bad_endpoints:
                    body = json.dumps({"endpoint": ep}, separators=(",", ":"))
                    status, _, _, _ = send_beam_request(srv.port, body)
                    self.assertEqual(status, 400, f"expected 400 for {ep}")

    def test_peer_ip_mismatch_returns_403_by_default(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            # Note: NO --allow-endpoint-mismatch flag! Client IP is 127.0.0.1, endpoint is 100.64.0.5.
            with ReceiverProcess(tmpdir) as srv:
                body = json.dumps({"endpoint": "100.64.0.5:38921"}, separators=(",", ":"))
                status, data, _, _ = send_beam_request(srv.port, body)
                self.assertEqual(status, 403)
                self.assertIn("endpoint_peer_mismatch", data)
                self.assertFalse(os.path.exists(srv.output_file))

    def test_allowed_peer_rejection_returns_403(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            with ReceiverProcess(
                tmpdir,
                extra_args=["--allowed-peer", "100.64.0.77", "--allow-endpoint-mismatch"],
            ) as srv:
                body = json.dumps({"endpoint": "100.64.0.77:38921"}, separators=(",", ":"))
                status, _, _, _ = send_beam_request(srv.port, body)
                self.assertEqual(status, 403)

    def test_auth_failure_lockout_and_rate_limit_return_429(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            # 1. Auth lockout after 5 auth failures -> 6th request gets 429 even if valid!
            with ReceiverProcess(tmpdir, extra_args=["--allow-endpoint-mismatch"]) as srv:
                body = json.dumps({"endpoint": "100.64.0.5:38921"}, separators=(",", ":"))
                for _ in range(5):
                    st, _, _, _ = send_beam_request(srv.port, body, sig="a" * 64)
                    self.assertEqual(st, 401)
                st_locked, _, _, _ = send_beam_request(srv.port, body)
                self.assertEqual(st_locked, 429)

        with tempfile.TemporaryDirectory() as tmpdir:
            # 2. General sliding-window rate limit after 10 valid requests -> 11th gets 429
            with ReceiverProcess(tmpdir, extra_args=["--allow-endpoint-mismatch"]) as srv:
                body = json.dumps({"endpoint": "100.64.0.5:38921"}, separators=(",", ":"))
                for i in range(10):
                    st, _, _, _ = send_beam_request(srv.port, body)
                    self.assertEqual(st, 200, f"request {i + 1} should succeed")
                st_11, _, _, _ = send_beam_request(srv.port, body)
                self.assertEqual(st_11, 429)

    def test_end_to_end_java_client_to_python_receiver(self):
        javac, java = find_javac_and_java()
        self.assertIsNotNone(javac, "javac required for Java->Python E2E test")
        self.assertIsNotNone(java, "java required for Java->Python E2E test")

        with tempfile.TemporaryDirectory() as tmpdir:
            build_dir = os.path.join(tmpdir, "classes")
            os.makedirs(build_dir)

            driver_src = os.path.join(tmpdir, "JavaBeamE2EDriver.java")
            with open(driver_src, "w", encoding="utf-8") as fh:
                fh.write(
                    """package com.epod.utilities;

public final class JavaBeamE2EDriver {
    public static void main(String[] args) {
        String targetHost = args[0];
        int targetPort = Integer.parseInt(args[1]);
        String token = args[2];
        String endpoint = args[3];
        long epochSec = System.currentTimeMillis() / 1000L;
        String nonceHex = "fedcba9876543210fedcba9876543210";
        AdbBeamClient.Result res = AdbBeamClient.sendBeam(
                targetHost,
                targetPort,
                token,
                endpoint,
                new byte[]{127, 0, 0, 1},
                epochSec,
                nonceHex,
                2500,
                3000);
        System.out.println(res.ok + "|" + res.httpStatus + "|" + res.adbConnected + "|" + res.message);
        if (!res.ok || res.httpStatus != 200 || !res.adbConnected) {
            System.exit(1);
        }
    }
}
"""
                )

            compile_proc = subprocess.run(
                [
                    javac,
                    "-source", "11",
                    "-target", "11",
                    "-d", build_dir,
                    os.path.join(JAVA_SRC_DIR, "WirelessAdbPolicy.java"),
                    os.path.join(JAVA_SRC_DIR, "AdbBeamPolicy.java"),
                    os.path.join(JAVA_SRC_DIR, "AdbBeamClient.java"),
                    driver_src,
                ],
                capture_output=True,
                text=True,
                timeout=30,
                check=False,
            )
            self.assertEqual(
                compile_proc.returncode,
                0,
                f"javac failed: {compile_proc.stderr}",
            )

            adb_log = os.path.join(tmpdir, "adb.log")
            adb_state = os.path.join(tmpdir, "adb.state")
            mock_adb = create_mock_adb(tmpdir, adb_log, adb_state)

            with ReceiverProcess(
                tmpdir,
                extra_args=["--allow-endpoint-mismatch"],
                auto_connect=True,
                mock_adb=mock_adb,
            ) as srv:
                run_proc = subprocess.run(
                    [
                        java,
                        "-cp", build_dir,
                        "com.epod.utilities.JavaBeamE2EDriver",
                        "100.64.0.2",
                        str(srv.port),
                        VALID_TOKEN,
                        "100.99.88.77:43210",
                    ],
                    capture_output=True,
                    text=True,
                    timeout=15,
                    check=False,
                )
                self.assertEqual(
                    run_proc.returncode,
                    0,
                    f"Java E2E driver failed: stdout={run_proc.stdout!r} stderr={run_proc.stderr!r}",
                )
                self.assertIn("true|200|true|", run_proc.stdout)
                with open(srv.output_file, "r", encoding="utf-8") as fh:
                    self.assertEqual(fh.read(), "100.99.88.77:43210\n")

    def test_adb_common_sh_fallback_connects_beamed_endpoint(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            cache_dir = os.path.join(tmpdir, "epod-kompakt")
            os.makedirs(cache_dir, mode=0o700)
            ep_file = os.path.join(cache_dir, "adb-endpoint")
            with open(ep_file, "w", encoding="utf-8") as fh:
                fh.write("100.88.77.66:41234\n")
            os.chmod(ep_file, 0o600)

            adb_log = os.path.join(tmpdir, "adb.log")
            adb_state = os.path.join(tmpdir, "adb.state")
            mock_adb = create_mock_adb(tmpdir, adb_log, adb_state)

            env = os.environ.copy()
            env["XDG_CACHE_HOME"] = tmpdir
            script = (
                f'source "{os.path.join(REPO_ROOT, "scripts", "adb-common.sh")}"\n'
                f'connect_and_select_adb_target "{mock_adb}" ""\n'
                'echo "TARGET=$ADB_TARGET"\n'
                'echo "ARGS=${ADB_ARGS[*]}"\n'
            )
            proc = subprocess.run(
                ["bash", "-c", script],
                env=env,
                capture_output=True,
                text=True,
                timeout=10,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, f"stderr={proc.stderr}")
            self.assertIn("TARGET=100.88.77.66:41234", proc.stdout)
            self.assertIn("ARGS=-s 100.88.77.66:41234", proc.stdout)

            # Reject non-Tailscale cached endpoint
            with open(ep_file, "w", encoding="utf-8") as fh:
                fh.write("192.168.1.50:5555\n")
            with open(adb_state, "w", encoding="utf-8") as fh:
                fh.write("")
            proc_bad = subprocess.run(
                ["bash", "-c", script],
                env=env,
                capture_output=True,
                text=True,
                timeout=10,
                check=False,
            )
            self.assertNotEqual(proc_bad.returncode, 0)
            self.assertIn("No authorized adb device connected.", proc_bad.stderr)

            # Unreachable valid Tailscale cached endpoint prints clear fallback error
            fail_adb = os.path.join(tmpdir, "fail-adb")
            with open(fail_adb, "w", encoding="utf-8") as fh:
                fh.write(
                    "#!/usr/bin/env bash\n"
                    'if [ "$1" = "devices" ]; then echo "List of devices attached"; exit 0; fi\n'
                    'if [ "$1" = "connect" ]; then echo "unable to connect"; exit 1; fi\n'
                    "exit 1\n"
                )
            os.chmod(fail_adb, 0o700)
            with open(ep_file, "w", encoding="utf-8") as fh:
                fh.write("100.88.77.66:41234\n")
            fail_script = (
                f'source "{os.path.join(REPO_ROOT, "scripts", "adb-common.sh")}"\n'
                f'connect_and_select_adb_target "{fail_adb}" ""\n'
            )
            proc_unreach = subprocess.run(
                ["bash", "-c", fail_script],
                env=env,
                capture_output=True,
                text=True,
                timeout=10,
                check=False,
            )
            self.assertNotEqual(proc_unreach.returncode, 0)
            self.assertIn("100.88.77.66:41234", proc_unreach.stderr)
            self.assertIn("unreachable", proc_unreach.stderr)


    def test_unknown_http_methods_gated_and_close_connection(self):
        def raw_exchange(port, raw_req):
            with socket.create_connection(("127.0.0.1", port), timeout=3) as s:
                s.settimeout(2)
                s.sendall(raw_req.encode("ascii"))
                chunks = []
                while True:
                    data = s.recv(4096)
                    if not data:
                        break
                    chunks.append(data)
                resp_raw = b"".join(chunks).decode("utf-8", errors="replace")
                # Connection must already be closed by the server (EOF reached without client close).
                return resp_raw

        # 1. Authorized peer: TRACE and FOO with Connection: keep-alive -> 405 JSON & closed
        with tempfile.TemporaryDirectory() as tmpdir:
            with ReceiverProcess(tmpdir, extra_args=["--allow-endpoint-mismatch"]) as srv:
                for method in ("TRACE", "FOO"):
                    req = (
                        f"{method} /v1/adb-endpoint HTTP/1.1\r\n"
                        f"Host: 127.0.0.1:{srv.port}\r\n"
                        "Connection: keep-alive\r\n\r\n"
                    )
                    resp = raw_exchange(srv.port, req)
                    head, _, body = resp.partition("\r\n\r\n")
                    self.assertTrue(head.startswith("HTTP/1.1 405 "), f"expected 405 for {method}: {head!r}")
                    self.assertIn("connection: close", head.lower())
                    parsed = json.loads(body)
                    self.assertEqual(parsed, {"ok": False, "error": "method_not_allowed"})

        # 2. Unauthorized peer: TRACE -> 403 JSON (gated before method check) & closed
        with tempfile.TemporaryDirectory() as tmpdir:
            with ReceiverProcess(
                tmpdir,
                extra_args=["--allowed-peer", "100.64.0.77", "--allow-endpoint-mismatch"],
            ) as srv:
                req = (
                    f"TRACE /v1/adb-endpoint HTTP/1.1\r\n"
                    f"Host: 127.0.0.1:{srv.port}\r\n"
                    "Connection: keep-alive\r\n\r\n"
                )
                resp = raw_exchange(srv.port, req)
                head, _, body = resp.partition("\r\n\r\n")
                self.assertTrue(head.startswith("HTTP/1.1 403 "), f"expected 403 for unauthorized TRACE: {head!r}")
                self.assertIn("connection: close", head.lower())
                parsed = json.loads(body)
                self.assertEqual(parsed, {"ok": False, "error": "forbidden_peer"})

    def test_duplicate_framing_and_auth_headers_rejected(self):
        def raw_post(port, extra_header_lines, body):
            body_bytes = body.encode("utf-8")
            req = (
                "POST /v1/adb-endpoint HTTP/1.1\r\n"
                f"Host: 127.0.0.1:{port}\r\n"
                "Content-Type: application/json\r\n"
                + "".join(f"{line}\r\n" for line in extra_header_lines)
                + "\r\n"
            ).encode("ascii") + body_bytes
            with socket.create_connection(("127.0.0.1", port), timeout=3) as s:
                s.settimeout(2)
                s.sendall(req)
                chunks = []
                while True:
                    data = s.recv(4096)
                    if not data:
                        break
                    chunks.append(data)
                resp = b"".join(chunks).decode("utf-8", errors="replace")
                head, _, resp_body = resp.partition("\r\n\r\n")
                status_code = int(head.split(" ", 2)[1])
                return status_code, json.loads(resp_body)

        with tempfile.TemporaryDirectory() as tmpdir:
            with ReceiverProcess(tmpdir, extra_args=["--allow-endpoint-mismatch"]) as srv:
                body = json.dumps({"endpoint": "100.64.0.5:38921"}, separators=(",", ":"))
                ts = str(int(time.time()))
                nonce = secrets.token_hex(16)
                sig = sign(VALID_TOKEN, ts, nonce, body)

                # Duplicate Content-Length -> 400
                st, payload = raw_post(
                    srv.port,
                    [
                        f"Content-Length: {len(body)}",
                        f"Content-Length: {len(body)}",
                        f"X-Beam-Timestamp: {ts}",
                        f"X-Beam-Nonce: {nonce}",
                        f"X-Beam-Signature: {sig}",
                    ],
                    body,
                )
                self.assertEqual(st, 400)
                self.assertEqual(payload.get("error"), "invalid_content_length")

                # Empty first Transfer-Encoding + second chunked -> 400
                st, payload = raw_post(
                    srv.port,
                    [
                        "Transfer-Encoding: ",
                        "Transfer-Encoding: chunked",
                        f"Content-Length: {len(body)}",
                        f"X-Beam-Timestamp: {ts}",
                        f"X-Beam-Nonce: {nonce}",
                        f"X-Beam-Signature: {sig}",
                    ],
                    body,
                )
                self.assertEqual(st, 400)
                self.assertEqual(payload.get("error"), "unsupported_transfer_encoding")

                # Duplicate X-Beam-Signature -> 401
                st, payload = raw_post(
                    srv.port,
                    [
                        f"Content-Length: {len(body)}",
                        f"X-Beam-Timestamp: {ts}",
                        f"X-Beam-Nonce: {nonce}",
                        f"X-Beam-Signature: {sig}",
                        f"X-Beam-Signature: {sig}",
                    ],
                    body,
                )
                self.assertEqual(st, 401)
                self.assertEqual(payload.get("error"), "unauthorized")

    def test_refuses_symlink_token_file_and_symlink_output_dir(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            real_token = os.path.join(tmpdir, "real-token")
            with open(real_token, "w", encoding="utf-8") as fh:
                fh.write(VALID_TOKEN + "\n")
            os.chmod(real_token, 0o600)
            link_token = os.path.join(tmpdir, "link-token")
            os.symlink(real_token, link_token)

            proc = subprocess.run(
                [
                    sys.executable,
                    RECEIVER_SCRIPT,
                    "--bind", "127.0.0.1",
                    "--port", str(pick_free_port()),
                    "--token-file", link_token,
                    "--output-file", os.path.join(tmpdir, "adb-endpoint"),
                    "--allow-loopback",
                ],
                capture_output=True,
                text=True,
                timeout=5,
                check=False,
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertNotIn(VALID_TOKEN, proc.stderr)
            self.assertNotIn(VALID_TOKEN, proc.stdout)

            # Verify atomic_write_private refuses symlink parent dir
            spec = importlib.util.spec_from_file_location("adb_beam_receiver", RECEIVER_SCRIPT)
            mod = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(mod)
            real_dir = os.path.join(tmpdir, "real-out")
            os.makedirs(real_dir, mode=0o700)
            link_dir = os.path.join(tmpdir, "link-out")
            os.symlink(real_dir, link_dir)
            with self.assertRaises(OSError):
                mod.atomic_write_private(os.path.join(link_dir, "adb-endpoint"), b"100.64.0.5:38921\n")

    def test_nonce_ttl_exceeds_double_timestamp_skew_and_adb_timeout(self):
        spec = importlib.util.spec_from_file_location("adb_beam_receiver_consts", RECEIVER_SCRIPT)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        self.assertGreater(mod.NONCE_TTL_SEC, 2 * mod.TIMESTAMP_SKEW_SEC)
        self.assertEqual(mod.ADB_TIMEOUT_SEC, 5)

    def test_end_to_end_java_multi_target_batch_to_two_python_receivers_and_offline_fault_tolerance(self):
        javac, java = find_javac_and_java()
        self.assertIsNotNone(javac, "javac required for multi-target Java->Python E2E test")
        self.assertIsNotNone(java, "java required for multi-target Java->Python E2E test")

        token_b = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
        with tempfile.TemporaryDirectory() as tmpdir:
            build_dir = os.path.join(tmpdir, "classes")
            os.makedirs(build_dir)
            dir_a = os.path.join(tmpdir, "host-a")
            dir_b = os.path.join(tmpdir, "host-b")
            os.makedirs(dir_a)
            os.makedirs(dir_b)

            driver_src = os.path.join(tmpdir, "JavaMultiBeamE2EDriver.java")
            with open(driver_src, "w", encoding="utf-8") as fh:
                fh.write(
                    """package com.epod.utilities;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;

public final class JavaMultiBeamE2EDriver {
    private static final SecureRandom RNG = new SecureRandom();

    public static void main(String[] args) {
        int portA = Integer.parseInt(args[0]);
        String tokenA = args[1];
        int portB = Integer.parseInt(args[2]);
        String tokenB = args[3];
        String endpoint = args[4];
        List<AdbBeamPolicy.Target> targets = Arrays.asList(
                new AdbBeamPolicy.Target("steammachine", "100.75.31.1", portA, tokenA),
                new AdbBeamPolicy.Target("elitedesk-server", "100.109.161.82", portB, tokenB));
        long epochSec = System.currentTimeMillis() / 1000L;
        AdbBeamClient.BatchSummary summary = AdbBeamClient.sendBeamBatch(
                targets,
                endpoint,
                (target, ep) -> {
                    byte[] nonceBytes = new byte[16];
                    RNG.nextBytes(nonceBytes);
                    return AdbBeamClient.sendBeam(
                            target.host,
                            target.port,
                            target.token,
                            ep,
                            new byte[]{127, 0, 0, 1},
                            epochSec,
                            AdbBeamPolicy.toLowerHex(nonceBytes),
                            1500,
                            3000);
                },
                null);
        System.out.println(summary.adbConnectedCount + "/" + summary.totalCount + "|" + summary.summaryMessage);
    }
}
"""
                )

            compile_proc = subprocess.run(
                [
                    javac,
                    "-source", "11",
                    "-target", "11",
                    "-d", build_dir,
                    os.path.join(JAVA_SRC_DIR, "WirelessAdbPolicy.java"),
                    os.path.join(JAVA_SRC_DIR, "AdbBeamPolicy.java"),
                    os.path.join(JAVA_SRC_DIR, "AdbBeamClient.java"),
                    driver_src,
                ],
                capture_output=True,
                text=True,
                timeout=30,
                check=False,
            )
            self.assertEqual(compile_proc.returncode, 0, f"javac failed: {compile_proc.stderr}")

            mock_adb_a = create_mock_adb(dir_a, os.path.join(dir_a, "adb.log"), os.path.join(dir_a, "adb.state"))
            mock_adb_b = create_mock_adb(dir_b, os.path.join(dir_b, "adb.log"), os.path.join(dir_b, "adb.state"))

            srv_a = ReceiverProcess(
                dir_a,
                extra_args=["--allow-endpoint-mismatch"],
                auto_connect=True,
                mock_adb=mock_adb_a,
            )
            srv_b = ReceiverProcess(
                dir_b,
                extra_args=["--allow-endpoint-mismatch"],
                auto_connect=True,
                mock_adb=mock_adb_b,
            )
            # Give host B its own distinct shared secret token before starting
            with open(srv_b.token_file, "w", encoding="utf-8") as fh:
                fh.write(token_b + "\n")
            os.chmod(srv_b.token_file, 0o600)

            with srv_a, srv_b:
                # 1. Both hosts online -> 2/2 connected
                run_both = subprocess.run(
                    [
                        java,
                        "-cp", build_dir,
                        "com.epod.utilities.JavaMultiBeamE2EDriver",
                        str(srv_a.port), VALID_TOKEN,
                        str(srv_b.port), token_b,
                        "100.78.49.72:41234",
                    ],
                    capture_output=True,
                    text=True,
                    timeout=15,
                    check=False,
                )
                self.assertEqual(run_both.returncode, 0, f"stderr={run_both.stderr}")
                self.assertEqual(run_both.stdout.strip(), "2/2|Beamed 2/2")
                with open(srv_a.output_file, "r", encoding="utf-8") as fh:
                    self.assertEqual(fh.read(), "100.78.49.72:41234\n")
                with open(srv_b.output_file, "r", encoding="utf-8") as fh:
                    self.assertEqual(fh.read(), "100.78.49.72:41234\n")

                # 2. One host offline (closed port) -> still beams to live host (1/2)
                dead_port = pick_free_port()
                run_one_down = subprocess.run(
                    [
                        java,
                        "-cp", build_dir,
                        "com.epod.utilities.JavaMultiBeamE2EDriver",
                        str(dead_port), VALID_TOKEN,
                        str(srv_b.port), token_b,
                        "100.78.49.72:41235",
                    ],
                    capture_output=True,
                    text=True,
                    timeout=15,
                    check=False,
                )
                self.assertEqual(run_one_down.returncode, 0, f"stderr={run_one_down.stderr}")
                self.assertEqual(run_one_down.stdout.strip(), "1/2|Beamed 1/2")
                with open(srv_b.output_file, "r", encoding="utf-8") as fh:
                    self.assertEqual(fh.read(), "100.78.49.72:41235\n")

    def test_multi_device_per_peer_cache_and_primary_peer_isolation(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            log_path = os.path.join(tmpdir, "adb.log")
            state_path = os.path.join(tmpdir, "adb.state")
            mock_adb = create_mock_adb(tmpdir, log_path, state_path)

            with ReceiverProcess(
                tmpdir,
                extra_args=[
                    "--allow-endpoint-mismatch",
                    "--primary-peer", "100.78.49.72",
                ],
                auto_connect=True,
                mock_adb=mock_adb,
            ) as srv:
                status_k, data_k, _, _ = send_beam_request(
                    srv.port, '{"endpoint":"100.78.49.72:38123"}'
                )
                self.assertEqual(status_k, 200, data_k)
                self.assertTrue(json.loads(data_k)["adb_connected"])

                status_z, data_z, _, _ = send_beam_request(
                    srv.port, '{"endpoint":"100.101.103.65:41234"}'
                )
                self.assertEqual(status_z, 200, data_z)
                self.assertTrue(json.loads(data_z)["adb_connected"])

                # Legacy adb-endpoint remains pinned to primary peer (Kompakt)
                with open(srv.output_file, "r", encoding="utf-8") as fh:
                    self.assertEqual(fh.read(), "100.78.49.72:38123\n")

                # Per-peer cache files hold each device independently with 0600 mode
                peers_dir = os.path.join(srv.out_dir, "peers")
                kompakt_ep = os.path.join(peers_dir, "100.78.49.72.endpoint")
                zfold_ep = os.path.join(peers_dir, "100.101.103.65.endpoint")
                zfold_json = os.path.join(peers_dir, "100.101.103.65.json")
                index_file = os.path.join(srv.out_dir, "adb-endpoints.json")

                with open(kompakt_ep, "r", encoding="utf-8") as fh:
                    self.assertEqual(fh.read(), "100.78.49.72:38123\n")
                with open(zfold_ep, "r", encoding="utf-8") as fh:
                    self.assertEqual(fh.read(), "100.101.103.65:41234\n")
                self.assertEqual(stat.S_IMODE(os.lstat(zfold_ep).st_mode), 0o600)
                self.assertEqual(stat.S_IMODE(os.lstat(zfold_json).st_mode), 0o600)
                self.assertEqual(stat.S_IMODE(os.lstat(index_file).st_mode), 0o600)

                with open(index_file, "r", encoding="utf-8") as fh:
                    index = json.load(fh)
                self.assertEqual(set(index.keys()), {"100.78.49.72", "100.101.103.65"})
                self.assertEqual(index["100.78.49.72"]["endpoint"], "100.78.49.72:38123")
                self.assertEqual(index["100.101.103.65"]["endpoint"], "100.101.103.65:41234")
                self.assertTrue(index["100.101.103.65"]["adb_connected"])

                # Both devices stay connected in mock ADB state
                with open(state_path, "r", encoding="utf-8") as fh:
                    state_lines = set(fh.read().splitlines())
                self.assertIn("100.78.49.72:38123\tdevice", state_lines)
                self.assertIn("100.101.103.65:41234\tdevice", state_lines)

    def test_rejects_invalid_primary_peer(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            token_file = os.path.join(tmpdir, "beam-token")
            with open(token_file, "w", encoding="utf-8") as fh:
                fh.write(VALID_TOKEN + "\n")
            os.chmod(token_file, 0o600)
            proc = subprocess.run(
                [
                    sys.executable,
                    RECEIVER_SCRIPT,
                    "--bind", "127.0.0.1",
                    "--allow-loopback",
                    "--token-file", token_file,
                    "--primary-peer", "192.168.1.50",
                ],
                capture_output=True,
                text=True,
                timeout=5,
                check=False,
            )
            self.assertEqual(proc.returncode, 2)
            self.assertIn("--primary-peer", proc.stderr)

    def test_refuses_symlink_output_dir_even_with_primary_peer_non_primary_beam(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            real_target = os.path.join(tmpdir, "real-dir")
            os.makedirs(real_target, mode=0o700)
            link_out_dir = os.path.join(tmpdir, "cache-out")
            os.symlink(real_target, link_out_dir)

            with ReceiverProcess(
                tmpdir,
                extra_args=[
                    "--allow-endpoint-mismatch",
                    "--primary-peer", "100.78.49.72",
                ],
            ) as srv:
                status, data, _, _ = send_beam_request(
                    srv.port, '{"endpoint":"100.101.103.65:41234"}'
                )
                self.assertEqual(status, 500, data)
                self.assertEqual(json.loads(data).get("error"), "write_failed")
                self.assertEqual(os.listdir(real_target), [])


if __name__ == "__main__":
    unittest.main(verbosity=2)
