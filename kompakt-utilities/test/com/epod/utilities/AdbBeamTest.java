package com.epod.utilities;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure Java 11 zero-dependency unit and socket tests for AdbBeamPolicy and AdbBeamClient.
 */
public final class AdbBeamTest {
    private static int passed = 0;

    private static final String VALID_TOKEN =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String VALID_NONCE = "00112233445566778899aabbccddeeff";
    private static final byte[] LOOPBACK = new byte[]{127, 0, 0, 1};

    public static void main(String[] args) throws Exception {
        testTailscaleIpv4ParsingAndBoundaries();
        testPortsTokensAndConfigured();
        testPayloadJsonAndMaskToken();
        testHmacGoldenVector();
        testShouldAutoBeamGatingAndDedup();
        testClientSuccessAndHmacVerification();
        testClientSuccessNotConnected();
        testClientAuthRejected401AndNoTokenLeak();
        testClientOversizedResponseCapped();
        testClientRejectsNonTailscaleHostWithoutSocket();
        testClientTimeoutHandling();
        System.out.println("ALL " + passed + " ADB BEAM TESTS PASSED");
    }

    private static void testTailscaleIpv4ParsingAndBoundaries() {
        assertBytes(new byte[]{100, 64, 0, 0}, AdbBeamPolicy.parseTailscaleIpv4Bytes("100.64.0.0"),
                "lower boundary 100.64.0.0 valid");
        assertBytes(new byte[]{100, 100, 42, 7}, AdbBeamPolicy.parseTailscaleIpv4Bytes("100.100.42.7"),
                "typical Tailscale IP valid");
        assertBytes(new byte[]{100, 127, (byte) 255, (byte) 255},
                AdbBeamPolicy.parseTailscaleIpv4Bytes("100.127.255.255"),
                "upper boundary 100.127.255.255 valid");

        // Outside 100.64.0.0/10
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("100.63.255.255"), "100.63.255.255 rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("100.128.0.0"), "100.128.0.0 rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("192.168.1.50"), "LAN IP rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("10.0.0.1"), "10/8 LAN rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("192.0.0.4"), "CLAT IP rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("127.0.0.1"), "loopback rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("0.0.0.0"), "0.0.0.0 rejected");

        // Non-canonical / malformed formats
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("100.064.0.1"), "leading zero octet rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("100.64.00.1"), "double zero octet rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("100.64.0.01"), "leading zero last octet rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes(" 100.64.0.1"), "leading space rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("100.64.0.1 "), "trailing space rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("100.64.0.1:18765"), "host:port rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("[100.64.0.1]"), "brackets rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("100.64.0.256"), "octet > 255 rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("100.64.0"), "3 octets rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("100.64.0.1.2"), "5 octets rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("100.64..1"), "empty octet rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes("tailscale.local"), "hostname rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes(""), "empty rejected");
        assertNull(AdbBeamPolicy.parseTailscaleIpv4Bytes(null), "null rejected");

        assertTrue(AdbBeamPolicy.isValidTargetHost("100.80.10.2"), "isValidTargetHost true");
        assertTrue(!AdbBeamPolicy.isValidTargetHost("192.168.1.2"), "isValidTargetHost false");
    }

    private static void testPortsTokensAndConfigured() {
        assertTrue(!AdbBeamPolicy.isValidTargetPort(0), "target port 0 invalid");
        assertTrue(!AdbBeamPolicy.isValidTargetPort(1023), "target port 1023 invalid");
        assertTrue(AdbBeamPolicy.isValidTargetPort(1024), "target port 1024 valid");
        assertTrue(AdbBeamPolicy.isValidTargetPort(AdbBeamPolicy.DEFAULT_PORT), "default port valid");
        assertTrue(AdbBeamPolicy.isValidTargetPort(65535), "target port 65535 valid");
        assertTrue(!AdbBeamPolicy.isValidTargetPort(65536), "target port 65536 invalid");

        assertTrue(!AdbBeamPolicy.isValidAdbPort(0), "adb port 0 invalid");
        assertTrue(AdbBeamPolicy.isValidAdbPort(1), "adb port 1 valid");
        assertTrue(AdbBeamPolicy.isValidAdbPort(5555), "adb port 5555 valid");
        assertTrue(AdbBeamPolicy.isValidAdbPort(65535), "adb port 65535 valid");
        assertTrue(!AdbBeamPolicy.isValidAdbPort(65536), "adb port 65536 invalid");

        String minToken = "abcdefghijklmnopqrstuvwxyz012345"; // 32 chars
        String maxToken = minToken + minToken + minToken + minToken; // 128 chars
        assertTrue(AdbBeamPolicy.isValidToken(minToken), "32-char token valid");
        assertTrue(AdbBeamPolicy.isValidToken(maxToken), "128-char token valid");
        assertTrue(AdbBeamPolicy.isValidToken("ABCD_efgh-0123456789_ABCDEF-6789"), "token with _ and - valid");
        assertTrue(!AdbBeamPolicy.isValidToken(minToken.substring(1)), "31-char token rejected");
        assertTrue(!AdbBeamPolicy.isValidToken(maxToken + "a"), "129-char token rejected");
        assertTrue(!AdbBeamPolicy.isValidToken(minToken.substring(0, 31) + " "), "space in token rejected");
        assertTrue(!AdbBeamPolicy.isValidToken(minToken.substring(0, 31) + "\n"), "newline in token rejected");
        assertTrue(!AdbBeamPolicy.isValidToken(minToken.substring(0, 31) + "!"), "punctuation in token rejected");
        assertTrue(!AdbBeamPolicy.isValidToken(null), "null token rejected");

        assertTrue(AdbBeamPolicy.isConfigured("100.64.0.2", 18765, VALID_TOKEN), "configured true");
        assertTrue(!AdbBeamPolicy.isConfigured("192.168.1.2", 18765, VALID_TOKEN), "non-tailscale host not configured");
        assertTrue(!AdbBeamPolicy.isConfigured("100.64.0.2", 80, VALID_TOKEN), "low port not configured");
        assertTrue(!AdbBeamPolicy.isConfigured("100.64.0.2", 18765, "short"), "short token not configured");

        assertTrue(AdbBeamPolicy.isBeamableEndpoint("100.64.1.5", 37421, true), "beamable when tailscale active");
        assertTrue(!AdbBeamPolicy.isBeamableEndpoint("100.64.1.5", 37421, false), "not beamable when tailscale inactive");
        assertTrue(!AdbBeamPolicy.isBeamableEndpoint("192.168.1.5", 37421, true), "LAN IP not beamable");
        assertTrue(!AdbBeamPolicy.isBeamableEndpoint("100.64.1.5", 0, true), "port 0 not beamable");
    }

    private static void testPayloadJsonAndMaskToken() {
        assertEquals("{\"endpoint\":\"100.77.88.99:41234\"}",
                AdbBeamPolicy.buildPayloadJson("100.77.88.99:41234"),
                "compact payload JSON matches");

        String[] badEndpoints = new String[]{
                null, "", "100.77.88.99", "100.77.88.99:0", "100.77.88.99:04123",
                "100.77.88.99:65536", "192.168.1.5:5555", "100.77.88.99:5555\n",
                "100.077.88.99:5555", "100.77.88.99:5555:1", "100.77.88.99:abc"
        };
        for (String bad : badEndpoints) {
            boolean threw = false;
            try {
                AdbBeamPolicy.buildPayloadJson(bad);
            } catch (IllegalArgumentException expected) {
                threw = true;
            }
            assertTrue(threw, "buildPayloadJson rejects bad endpoint: " + bad);
        }

        assertEquals("\u2022\u2022\u2022\u2022cdef", AdbBeamPolicy.maskToken(VALID_TOKEN),
                "maskToken exposes only last 4 chars");
        assertTrue(!AdbBeamPolicy.maskToken(VALID_TOKEN).contains("01234567"),
                "maskToken never exposes token prefix");
        assertEquals("Not set", AdbBeamPolicy.maskToken(null), "maskToken null -> Not set");
        assertEquals("Not set", AdbBeamPolicy.maskToken(""), "maskToken empty -> Not set");
        assertEquals("Not set", AdbBeamPolicy.maskToken("too_short"), "maskToken invalid -> Not set");
    }

    private static void testHmacGoldenVector() {
        // Golden vector verified against Python hmac.new(key, msg, hashlib.sha256).hexdigest():
        // token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        // epoch = 1700000000
        // nonce = "00112233445566778899aabbccddeeff"
        // body  = "{\"endpoint\":\"100.64.0.5:38921\"}"
        String body = AdbBeamPolicy.buildPayloadJson("100.64.0.5:38921");
        String sig = AdbBeamPolicy.computeSignatureHex(VALID_TOKEN, 1700000000L, VALID_NONCE, body);
        assertEquals(64, sig.length(), "HMAC hex length is 64");
        assertEquals(
                "a887fc9c44c959223248bcdf858935af82e82499a0a467554fb9e26190b7431f",
                sig,
                "HMAC-SHA256 matches exact golden vector");
    }

    private static void testShouldAutoBeamGatingAndDedup() {
        assertTrue(
                AdbBeamPolicy.shouldAutoBeam(true, true, true, true, true, "100.64.0.9", 39001, null),
                "auto-beam allowed on first resolved endpoint");
        assertTrue(
                !AdbBeamPolicy.shouldAutoBeam(true, true, true, true, true, "100.64.0.9", 39001, "100.64.0.9:39001"),
                "auto-beam dedups identical endpoint");
        assertTrue(
                AdbBeamPolicy.shouldAutoBeam(true, true, true, true, true, "100.64.0.9", 39002, "100.64.0.9:39001"),
                "auto-beam fires again when port changes");
        assertTrue(
                !AdbBeamPolicy.shouldAutoBeam(false, true, true, true, true, "100.64.0.9", 39001, null),
                "auto-beam blocked when disabled");
        assertTrue(
                !AdbBeamPolicy.shouldAutoBeam(true, false, true, true, true, "100.64.0.9", 39001, null),
                "auto-beam blocked when not configured");
        assertTrue(
                !AdbBeamPolicy.shouldAutoBeam(true, true, false, true, true, "100.64.0.9", 39001, null),
                "auto-beam blocked when tailscale inactive");
        assertTrue(
                !AdbBeamPolicy.shouldAutoBeam(true, true, true, false, true, "100.64.0.9", 39001, null),
                "auto-beam blocked when wireless adb disabled");
        assertTrue(
                !AdbBeamPolicy.shouldAutoBeam(true, true, true, true, false, "100.64.0.9", 39001, null),
                "auto-beam blocked when wifi disconnected");
        assertTrue(
                !AdbBeamPolicy.shouldAutoBeam(true, true, true, true, true, "192.168.1.9", 39001, null),
                "auto-beam blocked on non-Tailscale IP");
    }

    private static void testClientSuccessAndHmacVerification() throws Exception {
        AtomicReference<String> capturedRequestLine = new AtomicReference<>();
        AtomicReference<Map<String, String>> capturedHeaders = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();

        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByAddress(LOOPBACK))) {
            int port = server.getLocalPort();
            Thread t = new Thread(() -> {
                try (Socket s = server.accept()) {
                    ParsedRequest req = readHttpRequest(s.getInputStream());
                    capturedRequestLine.set(req.requestLine);
                    capturedHeaders.set(req.headers);
                    capturedBody.set(req.body);
                    String respBody = "{\"ok\":true,\"endpoint\":\"100.64.0.5:38921\",\"adb_connected\":true}";
                    writeHttpResponse(s.getOutputStream(), "200 OK", respBody);
                } catch (IOException ignored) {
                }
            });
            t.start();

            AdbBeamClient.Result res = AdbBeamClient.sendBeam(
                    "100.64.0.2",
                    port,
                    VALID_TOKEN,
                    "100.64.0.5:38921",
                    LOOPBACK,
                    1700000000L,
                    VALID_NONCE,
                    2000,
                    2000);
            t.join(3000);

            assertTrue(res.ok, "200 response ok=true");
            assertEquals(200, res.httpStatus, "httpStatus=200");
            assertTrue(res.adbConnected, "adbConnected=true parsed");
            assertEquals("POST /v1/adb-endpoint HTTP/1.1", capturedRequestLine.get(), "request line exact");

            Map<String, String> headers = capturedHeaders.get();
            assertEquals("100.64.0.2:" + port, headers.get("host"), "Host header exact");
            assertEquals("application/json", headers.get("content-type"), "Content-Type header");
            assertEquals("close", headers.get("connection"), "Connection: close header");
            assertEquals("1700000000", headers.get("x-beam-timestamp"), "timestamp header");
            assertEquals(VALID_NONCE, headers.get("x-beam-nonce"), "nonce header");

            String expectedSig = AdbBeamPolicy.computeSignatureHex(
                    VALID_TOKEN, 1700000000L, VALID_NONCE, capturedBody.get());
            assertEquals(expectedSig, headers.get("x-beam-signature"), "signature matches server check");
            assertEquals("{\"endpoint\":\"100.64.0.5:38921\"}", capturedBody.get(), "body exact");
        }
    }

    private static void testClientSuccessNotConnected() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByAddress(LOOPBACK))) {
            int port = server.getLocalPort();
            Thread t = new Thread(() -> {
                try (Socket s = server.accept()) {
                    readHttpRequest(s.getInputStream());
                    writeHttpResponse(s.getOutputStream(), "200 OK",
                            "{\"ok\":true,\"endpoint\":\"100.64.0.5:38921\",\"adb_connected\":false}");
                } catch (IOException ignored) {
                }
            });
            t.start();

            AdbBeamClient.Result res = AdbBeamClient.sendBeam(
                    "100.64.0.2", port, VALID_TOKEN, "100.64.0.5:38921",
                    LOOPBACK, 1700000000L, VALID_NONCE, 2000, 2000);
            t.join(3000);

            assertTrue(res.ok, "200 response ok=true");
            assertEquals(200, res.httpStatus, "httpStatus=200");
            assertTrue(!res.adbConnected, "adbConnected=false parsed");
        }
    }

    private static void testClientAuthRejected401AndNoTokenLeak() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByAddress(LOOPBACK))) {
            int port = server.getLocalPort();
            Thread t = new Thread(() -> {
                try (Socket s = server.accept()) {
                    readHttpRequest(s.getInputStream());
                    writeHttpResponse(s.getOutputStream(), "401 Unauthorized",
                            "{\"ok\":false,\"error\":\"unauthorized\"}");
                } catch (IOException ignored) {
                }
            });
            t.start();

            AdbBeamClient.Result res = AdbBeamClient.sendBeam(
                    "100.64.0.2", port, VALID_TOKEN, "100.64.0.5:38921",
                    LOOPBACK, 1700000000L, VALID_NONCE, 2000, 2000);
            t.join(3000);

            assertTrue(!res.ok, "401 response ok=false");
            assertEquals(401, res.httpStatus, "httpStatus=401");
            assertTrue(!res.adbConnected, "adbConnected=false on 401");
            assertTrue(!res.message.contains(VALID_TOKEN), "401 message does not leak token");
        }
    }

    private static void testClientOversizedResponseCapped() throws Exception {
        AtomicBoolean serverStoppedEarly = new AtomicBoolean(false);
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByAddress(LOOPBACK))) {
            int port = server.getLocalPort();
            Thread t = new Thread(() -> {
                try (Socket s = server.accept()) {
                    readHttpRequest(s.getInputStream());
                    OutputStream out = s.getOutputStream();
                    String header = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{\"adb_connected\":true,\"pad\":\"";
                    out.write(header.getBytes(StandardCharsets.US_ASCII));
                    byte[] chunk = new byte[4096];
                    Arrays.fill(chunk, (byte) 'A');
                    for (int i = 0; i < 64; i++) {
                        out.write(chunk);
                        out.flush();
                    }
                } catch (IOException e) {
                    serverStoppedEarly.set(true);
                }
            });
            t.start();

            long startMs = System.currentTimeMillis();
            AdbBeamClient.Result res = AdbBeamClient.sendBeam(
                    "100.64.0.2", port, VALID_TOKEN, "100.64.0.5:38921",
                    LOOPBACK, 1700000000L, VALID_NONCE, 2000, 2000);
            long elapsedMs = System.currentTimeMillis() - startMs;
            t.join(3000);

            assertTrue(res.ok, "oversized 200 still succeeds after 1024B cap");
            assertEquals(200, res.httpStatus, "httpStatus=200 on oversized response");
            assertTrue(res.adbConnected, "adb_connected parsed from first 1024B");
            assertTrue(elapsedMs < 1500, "client stops promptly at 1024B without reading full stream");
        }
    }

    private static void testClientRejectsNonTailscaleHostWithoutSocket() throws Exception {
        AtomicBoolean accepted = new AtomicBoolean(false);
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByAddress(LOOPBACK))) {
            int port = server.getLocalPort();
            server.setSoTimeout(300);
            Thread t = new Thread(() -> {
                try (Socket ignored = server.accept()) {
                    accepted.set(true);
                } catch (IOException expected) {
                }
            });
            t.start();

            AdbBeamClient.Result res = AdbBeamClient.sendBeam(
                    "127.0.0.1", port, VALID_TOKEN, "100.64.0.5:38921");
            t.join(1000);

            assertTrue(!res.ok, "public sendBeam rejects 127.0.0.1");
            assertEquals(0, res.httpStatus, "no HTTP status when rejected locally");
            assertTrue(!accepted.get(), "no socket opened for non-Tailscale target");
            assertTrue(!res.message.contains(VALID_TOKEN), "error message never leaks token");
        }
    }

    private static void testClientTimeoutHandling() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByAddress(LOOPBACK))) {
            int port = server.getLocalPort();
            Thread t = new Thread(() -> {
                try (Socket s = server.accept()) {
                    readHttpRequest(s.getInputStream());
                    Thread.sleep(600);
                } catch (Exception ignored) {
                }
            });
            t.start();

            AdbBeamClient.Result res = AdbBeamClient.sendBeam(
                    "100.64.0.2", port, VALID_TOKEN, "100.64.0.5:38921",
                    LOOPBACK, 1700000000L, VALID_NONCE, 500, 150);
            t.join(2000);

            assertEquals(10000, AdbBeamClient.DEFAULT_READ_TIMEOUT_MS,
                "default read timeout allows synchronous adb connect");
        assertTrue(!res.ok, "timed-out response ok=false");
            assertEquals(0, res.httpStatus, "httpStatus=0 on timeout");
            assertTrue(res.message.toLowerCase().contains("timed out"), "timeout message clear");
            assertTrue(!res.message.contains(VALID_TOKEN), "timeout message never leaks token");
        }
    }

    private static final class ParsedRequest {
        final String requestLine;
        final Map<String, String> headers;
        final String body;

        ParsedRequest(String requestLine, Map<String, String> headers, String body) {
            this.requestLine = requestLine;
            this.headers = headers;
            this.body = body;
        }
    }

    private static ParsedRequest readHttpRequest(InputStream in) throws IOException {
        ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
        int matched = 0;
        byte[] sep = new byte[]{'\r', '\n', '\r', '\n'};
        while (matched < 4) {
            int b = in.read();
            if (b < 0) {
                break;
            }
            headerBuf.write(b);
            if (b == sep[matched]) {
                matched++;
            } else {
                matched = (b == sep[0]) ? 1 : 0;
            }
        }
        String headerText = new String(headerBuf.toByteArray(), StandardCharsets.US_ASCII);
        String[] lines = headerText.split("\r\n");
        String reqLine = lines.length > 0 ? lines[0] : "";
        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int idx = lines[i].indexOf(':');
            if (idx > 0) {
                headers.put(
                        lines[i].substring(0, idx).trim().toLowerCase(),
                        lines[i].substring(idx + 1).trim());
            }
        }
        int cl = Integer.parseInt(headers.getOrDefault("content-length", "0"));
        byte[] bodyBytes = new byte[cl];
        int read = 0;
        while (read < cl) {
            int n = in.read(bodyBytes, read, cl - read);
            if (n < 0) {
                break;
            }
            read += n;
        }
        return new ParsedRequest(reqLine, headers, new String(bodyBytes, 0, read, StandardCharsets.UTF_8));
    }

    private static void writeHttpResponse(OutputStream out, String status, String body) throws IOException {
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        String resp = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + bodyBytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.write(bodyBytes);
        out.flush();
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
        passed++;
    }

    private static void assertNull(Object actual, String msg) {
        if (actual != null) {
            throw new AssertionError("FAIL: " + msg + " (expected null, got " + actual + ")");
        }
        passed++;
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void assertBytes(byte[] expected, byte[] actual, String msg) {
        if (!Arrays.equals(expected, actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected="
                    + Arrays.toString(expected) + ", actual=" + Arrays.toString(actual) + ")");
        }
        passed++;
    }
}
