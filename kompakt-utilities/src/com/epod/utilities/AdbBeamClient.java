package com.epod.utilities;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.regex.Pattern;

/**
 * Pure Java 11 raw-socket HTTP/1.1 client for beaming Wireless ADB endpoints to a Tailscale peer.
 * Connects strictly by raw IPv4 bytes (no DNS, no redirects, no Android cleartext policy needed).
 */
public final class AdbBeamClient {
    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 2500;
    public static final int DEFAULT_READ_TIMEOUT_MS = 10000;
    static final int MAX_RESPONSE_BYTES = 1024;

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Pattern ADB_CONNECTED_TRUE_PATTERN =
            Pattern.compile("\"adb_connected\"\\s*:\\s*true\\b");

    private AdbBeamClient() {}

    public static final class Result {
        public final boolean ok;
        public final int httpStatus;
        public final boolean adbConnected;
        public final String message;

        public Result(boolean ok, int httpStatus, boolean adbConnected, String message) {
            this.ok = ok;
            this.httpStatus = httpStatus;
            this.adbConnected = adbConnected;
            this.message = message != null ? message : "";
        }
    }

    public static final class TargetResult {
        public final AdbBeamPolicy.Target target;
        public final Result result;

        public TargetResult(AdbBeamPolicy.Target target, Result result) {
            this.target = target;
            this.result = result != null ? result : new Result(false, 0, false, "Beam failed");
        }

        public String shortStatus() {
            if (result.ok) {
                return result.adbConnected ? "Connected" : "ADB off";
            }
            String msg = result.message;
            if ("Connection timed out".equals(msg)) {
                return "Timed out";
            }
            if ("Receiver unreachable".equals(msg)) {
                return "Offline";
            }
            if (msg == null || msg.isEmpty()) {
                return "Failed";
            }
            return msg.length() <= 24 ? msg : msg.substring(0, 24);
        }
    }

    public static final class BatchSummary {
        public final List<TargetResult> results;
        public final int totalCount;
        public final int okCount;
        public final int adbConnectedCount;
        public final int failedCount;
        public final boolean anyOk;
        public final boolean anyConnected;
        public final boolean allConnected;
        public final boolean adbOffWarning;
        public final String summaryMessage;

        BatchSummary(List<TargetResult> results) {
            List<TargetResult> copy = results != null
                    ? Collections.unmodifiableList(new ArrayList<>(results))
                    : Collections.emptyList();
            this.results = copy;
            this.totalCount = copy.size();
            int ok = 0;
            int connected = 0;
            for (TargetResult tr : copy) {
                if (tr != null && tr.result != null && tr.result.ok) {
                    ok++;
                    if (tr.result.adbConnected) {
                        connected++;
                    }
                }
            }
            this.okCount = ok;
            this.adbConnectedCount = connected;
            this.failedCount = totalCount - ok;
            this.anyOk = ok > 0;
            this.anyConnected = connected > 0;
            this.allConnected = totalCount > 0 && connected == totalCount;
            this.adbOffWarning = ok > 0 && connected == 0;
            this.summaryMessage = buildSummaryMessage(copy, totalCount, ok, connected);
        }

        private static String buildSummaryMessage(
                List<TargetResult> results, int total, int ok, int connected) {
            if (total <= 0) {
                return "Not configured";
            }
            if (total == 1) {
                TargetResult only = results.get(0);
                if (only.result.ok) {
                    return only.result.adbConnected ? "Beamed" : "Beamed (ADB off)";
                }
                String msg = only.result.message;
                if (msg == null || msg.isEmpty()) {
                    return "Beam failed";
                }
                return msg.length() <= 32 ? msg : msg.substring(0, 32);
            }
            if (connected > 0) {
                return "Beamed " + connected + "/" + total;
            }
            if (ok > 0) {
                return "Beamed (ADB off)";
            }
            return "Failed (0/" + total + ")";
        }
    }

    public interface ProgressListener {
        void onTargetCompleted(int completedCount, int totalCount, TargetResult outcome);
    }

    interface TargetSender {
        Result send(AdbBeamPolicy.Target target, String endpoint);
    }

    public static BatchSummary sendBeamBatch(
            List<AdbBeamPolicy.Target> targets,
            String endpoint,
            ProgressListener progressListener) {
        return sendBeamBatch(
                targets,
                endpoint,
                DEFAULT_CONNECT_TIMEOUT_MS,
                DEFAULT_READ_TIMEOUT_MS,
                progressListener);
    }

    public static BatchSummary sendBeamBatch(
            List<AdbBeamPolicy.Target> targets,
            String endpoint,
            int connectTimeoutMs,
            int readTimeoutMs,
            ProgressListener progressListener) {
        final int connMs = connectTimeoutMs > 0 ? connectTimeoutMs : DEFAULT_CONNECT_TIMEOUT_MS;
        final int readMs = readTimeoutMs > 0 ? readTimeoutMs : DEFAULT_READ_TIMEOUT_MS;
        return sendBeamBatch(
                targets,
                endpoint,
                (target, ep) -> sendBeam(target.host, target.port, target.token, ep, connMs, readMs),
                progressListener);
    }

    static BatchSummary sendBeamBatch(
            List<AdbBeamPolicy.Target> targets,
            String endpoint,
            TargetSender sender,
            ProgressListener progressListener) {
        List<AdbBeamPolicy.Target> valid = new ArrayList<>();
        if (targets != null) {
            for (AdbBeamPolicy.Target t : targets) {
                if (t != null && t.isValid() && valid.size() < AdbBeamPolicy.MAX_TARGETS) {
                    valid.add(t);
                }
            }
        }
        int total = valid.size();
        if (total == 0) {
            return new BatchSummary(Collections.emptyList());
        }
        if (total == 1) {
            AdbBeamPolicy.Target only = valid.get(0);
            TargetResult tr = invokeTargetSafely(only, endpoint, sender);
            notifyProgressSafely(progressListener, 1, 1, tr);
            return new BatchSummary(Collections.singletonList(tr));
        }

        final AtomicReferenceArray<TargetResult> outcomes = new AtomicReferenceArray<>(total);
        final Object progressLock = new Object();
        final int[] completedCount = new int[]{0};
        final boolean[] batchFinished = new boolean[]{false};
        Thread[] workers = new Thread[total];

        for (int i = 0; i < total; i++) {
            final int idx = i;
            final AdbBeamPolicy.Target target = valid.get(i);
            Thread worker = new Thread(() -> {
                TargetResult tr = invokeTargetSafely(target, endpoint, sender);
                outcomes.set(idx, tr);
                synchronized (progressLock) {
                    if (batchFinished[0]) {
                        return;
                    }
                    int done = ++completedCount[0];
                    notifyProgressSafely(progressListener, done, total, tr);
                }
            }, "adb-beam-target-" + i);
            worker.setDaemon(true);
            workers[i] = worker;
            worker.start();
        }

        boolean interrupted = false;
        for (int i = 0; i < total; i++) {
            try {
                workers[i].join();
            } catch (InterruptedException e) {
                interrupted = true;
                for (int j = i; j < total; j++) {
                    workers[j].interrupt();
                }
                break;
            }
        }
        synchronized (progressLock) {
            batchFinished[0] = true;
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }

        List<TargetResult> ordered = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            TargetResult tr = outcomes.get(i);
            if (tr == null) {
                tr = new TargetResult(valid.get(i), new Result(false, 0, false, "Beam interrupted"));
            }
            ordered.add(tr);
        }
        return new BatchSummary(ordered);
    }

    private static TargetResult invokeTargetSafely(
            AdbBeamPolicy.Target target, String endpoint, TargetSender sender) {
        try {
            Result res = sender.send(target, endpoint);
            return new TargetResult(target, res);
        } catch (RuntimeException e) {
            return new TargetResult(target, new Result(false, 0, false, "Beam failed"));
        }
    }

    private static void notifyProgressSafely(
            ProgressListener listener, int done, int total, TargetResult outcome) {
        if (listener == null) {
            return;
        }
        try {
            listener.onTargetCompleted(done, total, outcome);
        } catch (RuntimeException ignored) {
        }
    }

    public static Result sendBeam(
            String targetHost, int targetPort, String token, String endpoint) {
        return sendBeam(
                targetHost,
                targetPort,
                token,
                endpoint,
                DEFAULT_CONNECT_TIMEOUT_MS,
                DEFAULT_READ_TIMEOUT_MS);
    }

    public static Result sendBeam(
            String targetHost,
            int targetPort,
            String token,
            String endpoint,
            int connectTimeoutMs,
            int readTimeoutMs) {
        byte[] addrBytes = AdbBeamPolicy.parseTailscaleIpv4Bytes(targetHost);
        if (addrBytes == null) {
            return new Result(false, 0, false, "Invalid Tailscale target host");
        }
        byte[] nonceBytes = new byte[16];
        SECURE_RANDOM.nextBytes(nonceBytes);
        String nonceHex = AdbBeamPolicy.toLowerHex(nonceBytes);
        long epochSec = System.currentTimeMillis() / 1000L;
        return sendBeam(
                targetHost,
                targetPort,
                token,
                endpoint,
                addrBytes,
                epochSec,
                nonceHex,
                connectTimeoutMs,
                readTimeoutMs);
    }

    static Result sendBeam(
            String targetHost,
            int targetPort,
            String token,
            String endpoint,
            byte[] connectAddrBytes,
            long epochSec,
            String nonceHex,
            int connectTimeoutMs,
            int readTimeoutMs) {
        if (!AdbBeamPolicy.isValidTargetHost(targetHost)) {
            return new Result(false, 0, false, "Invalid Tailscale target host");
        }
        if (!AdbBeamPolicy.isValidTargetPort(targetPort)) {
            return new Result(false, 0, false, "Invalid target port");
        }
        if (!AdbBeamPolicy.isValidToken(token)) {
            return new Result(false, 0, false, "Invalid beam token");
        }
        if (!AdbBeamPolicy.isValidEndpoint(endpoint)) {
            return new Result(false, 0, false, "Invalid Tailscale ADB endpoint");
        }
        if (connectAddrBytes == null || connectAddrBytes.length != 4) {
            return new Result(false, 0, false, "Invalid connect address");
        }
        if (!AdbBeamPolicy.isValidNonceHex(nonceHex)) {
            return new Result(false, 0, false, "Invalid nonce");
        }
        if (connectTimeoutMs <= 0 || readTimeoutMs <= 0) {
            return new Result(false, 0, false, "Invalid timeout");
        }

        String body = AdbBeamPolicy.buildPayloadJson(endpoint);
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        String signatureHex = AdbBeamPolicy.computeSignatureHex(token, epochSec, nonceHex, body);

        StringBuilder req = new StringBuilder(256 + bodyBytes.length);
        req.append("POST ").append(AdbBeamPolicy.ENDPOINT_PATH).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(targetHost).append(':').append(targetPort).append("\r\n");
        req.append("Content-Type: application/json\r\n");
        req.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        req.append("Connection: close\r\n");
        req.append("X-Beam-Timestamp: ").append(epochSec).append("\r\n");
        req.append("X-Beam-Nonce: ").append(nonceHex).append("\r\n");
        req.append("X-Beam-Signature: ").append(signatureHex).append("\r\n");
        req.append("\r\n");
        byte[] headerBytes = req.toString().getBytes(StandardCharsets.US_ASCII);

        try (Socket socket = new Socket()) {
            InetAddress addr = InetAddress.getByAddress(connectAddrBytes);
            socket.connect(new InetSocketAddress(addr, targetPort), connectTimeoutMs);
            socket.setSoTimeout(readTimeoutMs);

            OutputStream out = socket.getOutputStream();
            out.write(headerBytes);
            out.write(bodyBytes);
            out.flush();

            byte[] responseBytes = readBounded(socket.getInputStream(), MAX_RESPONSE_BYTES);
            return parseResponse(responseBytes);
        } catch (SocketTimeoutException e) {
            return new Result(false, 0, false, "Connection timed out");
        } catch (ConnectException e) {
            return new Result(false, 0, false, "Receiver unreachable");
        } catch (IOException e) {
            return new Result(false, 0, false, "Connection failed");
        }
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 512));
        byte[] buf = new byte[256];
        int remaining = maxBytes;
        while (remaining > 0) {
            int n = in.read(buf, 0, Math.min(buf.length, remaining));
            if (n < 0) {
                break;
            }
            if (n > 0) {
                out.write(buf, 0, n);
                remaining -= n;
            }
        }
        return out.toByteArray();
    }

    static Result parseResponse(byte[] responseBytes) {
        if (responseBytes == null || responseBytes.length == 0) {
            return new Result(false, 0, false, "Empty response");
        }
        String raw = new String(responseBytes, StandardCharsets.UTF_8);
        int lineEnd = raw.indexOf('\n');
        String statusLine = lineEnd >= 0 ? raw.substring(0, lineEnd) : raw;
        if (statusLine.endsWith("\r")) {
            statusLine = statusLine.substring(0, statusLine.length() - 1);
        }
        int statusCode = parseStatusCode(statusLine);
        if (statusCode <= 0) {
            return new Result(false, 0, false, "Malformed response");
        }

        String body = extractBody(raw);
        if (statusCode == 200) {
            boolean adbConnected = ADB_CONNECTED_TRUE_PATTERN.matcher(body).find();
            return new Result(true, 200, adbConnected, adbConnected ? "Beamed & connected" : "Beamed");
        }
        return new Result(false, statusCode, false, formatErrorStatus(statusCode));
    }

    private static int parseStatusCode(String statusLine) {
        if (statusLine == null || !statusLine.startsWith("HTTP/1.")) {
            return -1;
        }
        int firstSpace = statusLine.indexOf(' ');
        if (firstSpace < 0 || firstSpace + 4 > statusLine.length()) {
            return -1;
        }
        int code = 0;
        for (int i = firstSpace + 1; i < firstSpace + 4; i++) {
            char c = statusLine.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            code = code * 10 + (c - '0');
        }
        if (firstSpace + 4 < statusLine.length() && statusLine.charAt(firstSpace + 4) != ' ') {
            return -1;
        }
        return (code >= 100 && code <= 599) ? code : -1;
    }

    private static String extractBody(String raw) {
        int sep = raw.indexOf("\r\n\r\n");
        if (sep >= 0) {
            return raw.substring(sep + 4).trim();
        }
        sep = raw.indexOf("\n\n");
        if (sep >= 0) {
            return raw.substring(sep + 2).trim();
        }
        return "";
    }

    private static String formatErrorStatus(int statusCode) {
        switch (statusCode) {
            case 400:
                return "Invalid request (400)";
            case 401:
                return "Auth failed (401)";
            case 403:
                return "Forbidden (403)";
            case 404:
                return "Not found (404)";
            case 405:
                return "Method not allowed (405)";
            case 413:
                return "Payload too large (413)";
            case 429:
                return "Rate limited (429)";
            default:
                return "Receiver error (" + statusCode + ")";
        }
    }
}
