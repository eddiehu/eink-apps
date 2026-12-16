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

    public static Result sendBeam(
            String targetHost, int targetPort, String token, String endpoint) {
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
                DEFAULT_CONNECT_TIMEOUT_MS,
                DEFAULT_READ_TIMEOUT_MS);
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
