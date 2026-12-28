package com.epod.utilities;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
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
        testMultiTargetPolicySerializationAndMutations();
        testBatchParallelFaultToleranceAndSummaries();
        testBatchDualSocketEndToEnd();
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

    private static void testMultiTargetPolicySerializationAndMutations() {
        String token2 = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
        AdbBeamPolicy.Target steam = new AdbBeamPolicy.Target("Steam Machine", "100.75.31.1", 18765, VALID_TOKEN);
        AdbBeamPolicy.Target elite = new AdbBeamPolicy.Target("elitedesk-server", "100.109.161.82", 18765, token2);

        assertTrue(steam.isValid(), "steam target valid");
        assertTrue(elite.isValid(), "elitedesk target valid");
        assertEquals("Steam Machine", steam.displayName(), "label used for displayName");
        assertEquals("100.75.31.1", new AdbBeamPolicy.Target("", "100.75.31.1", 18765, VALID_TOKEN).displayName(),
                "host fallback for empty label");
        assertEquals("cleanlabel", AdbBeamPolicy.sanitizeLabel("  clean\t\n|label  "),
                "sanitizeLabel strips control/tab/pipe");
        assertEquals(AdbBeamPolicy.MAX_LABEL_LEN,
                AdbBeamPolicy.sanitizeLabel("123456789012345678901234567890").length(),
                "sanitizeLabel caps length");

        String serialized = AdbBeamPolicy.serializeTargets(Arrays.asList(steam, elite));
        List<AdbBeamPolicy.Target> parsed = AdbBeamPolicy.parseTargets(serialized);
        assertEquals(2, parsed.size(), "round-trip preserves both targets");
        assertEquals(steam, parsed.get(0), "target 0 exact match");
        assertEquals(elite, parsed.get(1), "target 1 exact match");

        // Corrupt lines, non-Tailscale IPs, and duplicates ignored on parse
        String noisy = "badline\n"
                + "192.168.1.10\t18765\t" + VALID_TOKEN + "\tlan\n"
                + "100.75.31.1\tnotaport\t" + VALID_TOKEN + "\tbadport\n"
                + serialized
                + "100.75.31.1\t19999\t" + token2 + "\tdup\n";
        List<AdbBeamPolicy.Target> cleaned = AdbBeamPolicy.parseTargets(noisy);
        assertEquals(2, cleaned.size(), "parseTargets skips corrupt/non-Tailscale/duplicate lines");
        assertEquals(18765, cleaned.get(0).port, "first entry kept on duplicate host");

        // Upsert updates existing host and preserves label when incoming label is blank
        AdbBeamPolicy.Target steamUpdated = new AdbBeamPolicy.Target("", "100.75.31.1", 18766, token2);
        List<AdbBeamPolicy.Target> afterUpsert = AdbBeamPolicy.upsertTarget(parsed, steamUpdated);
        assertEquals(2, afterUpsert.size(), "upsert keeps count at 2");
        assertEquals("Steam Machine", afterUpsert.get(0).label, "upsert preserves label when blank");
        assertEquals(18766, afterUpsert.get(0).port, "upsert updates port");
        assertEquals(token2, afterUpsert.get(0).token, "upsert updates token");
        assertEquals(elite, afterUpsert.get(1), "upsert does not disturb other target");

        // Replace target IP in place
        AdbBeamPolicy.Target eliteMoved = new AdbBeamPolicy.Target("elitedesk-v2", "100.109.161.83", 18765, token2);
        List<AdbBeamPolicy.Target> afterReplace = AdbBeamPolicy.replaceTarget(afterUpsert, "100.109.161.82", eliteMoved);
        assertEquals(2, afterReplace.size(), "replaceTarget keeps count at 2");
        assertEquals("100.109.161.83", afterReplace.get(1).host, "replaceTarget updates host");

        // Replace target keeping same host explicitly clears label when blank
        AdbBeamPolicy.Target steamClearedLabel = new AdbBeamPolicy.Target("", "100.75.31.1", 18766, token2);
        List<AdbBeamPolicy.Target> afterClearLabel =
                AdbBeamPolicy.replaceTarget(afterReplace, "100.75.31.1", steamClearedLabel);
        assertEquals(2, afterClearLabel.size(), "same-host replaceTarget keeps count");
        assertEquals("", afterClearLabel.get(0).label, "same-host replaceTarget clears label");
        assertEquals("100.75.31.1", afterClearLabel.get(0).displayName(), "cleared label falls back to host");

        // Max targets limit enforced
        List<AdbBeamPolicy.Target> full = new ArrayList<>(afterReplace);
        full = AdbBeamPolicy.upsertTarget(full, new AdbBeamPolicy.Target("t3", "100.64.0.3", 18765, VALID_TOKEN));
        full = AdbBeamPolicy.upsertTarget(full, new AdbBeamPolicy.Target("t4", "100.64.0.4", 18765, VALID_TOKEN));
        assertEquals(AdbBeamPolicy.MAX_TARGETS, full.size(), "allows up to MAX_TARGETS");
        assertNull(AdbBeamPolicy.upsertTarget(full, new AdbBeamPolicy.Target("t5", "100.64.0.5", 18765, VALID_TOKEN)),
                "rejects target beyond MAX_TARGETS");
        assertTrue(AdbBeamPolicy.upsertTarget(full, new AdbBeamPolicy.Target("t4-new", "100.64.0.4", 18769, VALID_TOKEN)) != null,
                "allows updating existing host even when at MAX_TARGETS");

        // Remove by host
        List<AdbBeamPolicy.Target> afterRemove = AdbBeamPolicy.removeTargetByHost(parsed, "100.75.31.1");
        assertEquals(1, afterRemove.size(), "removeTargetByHost removes matching host");
        assertEquals("100.109.161.82", afterRemove.get(0).host, "remaining host intact");
    }

    private static void testBatchParallelFaultToleranceAndSummaries() {
        String token2 = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
        AdbBeamPolicy.Target steam = new AdbBeamPolicy.Target("steammachine", "100.75.31.1", 18765, VALID_TOKEN);
        AdbBeamPolicy.Target elite = new AdbBeamPolicy.Target("elitedesk-server", "100.109.161.82", 18765, token2);
        List<AdbBeamPolicy.Target> both = Arrays.asList(steam, elite);

        // 1. Parallel execution + partial success (1 offline/slow, 1 connected)
        List<String> progressEvents = new CopyOnWriteArrayList<>();
        long t0 = System.currentTimeMillis();
        AdbBeamClient.BatchSummary partial = AdbBeamClient.sendBeamBatch(
                both,
                "100.78.49.72:41234",
                (target, ep) -> {
                    try {
                        Thread.sleep(target.host.equals("100.75.31.1") ? 220 : 180);
                    } catch (InterruptedException ignored) {
                    }
                    if (target.host.equals("100.75.31.1")) {
                        return new AdbBeamClient.Result(false, 0, false, "Receiver unreachable");
                    }
                    return new AdbBeamClient.Result(true, 200, true, "Beamed & connected");
                },
                (done, total, out) -> progressEvents.add(done + "/" + total + ":" + out.target.host));
        long elapsed = System.currentTimeMillis() - t0;

        assertTrue(elapsed < 370, "targets execute in parallel (elapsed=" + elapsed + "ms)");
        assertEquals(2, partial.totalCount, "partial totalCount=2");
        assertEquals(1, partial.okCount, "partial okCount=1");
        assertEquals(1, partial.adbConnectedCount, "partial adbConnectedCount=1");
        assertEquals(1, partial.failedCount, "partial failedCount=1");
        assertTrue(partial.anyOk && partial.anyConnected && !partial.allConnected && !partial.adbOffWarning,
                "partial flags accurate");
        assertEquals("Beamed 1/2", partial.summaryMessage, "partial summary message");
        assertEquals("Offline", partial.results.get(0).shortStatus(), "target 0 status preserved in order");
        assertEquals("Connected", partial.results.get(1).shortStatus(), "target 1 status preserved in order");
        assertEquals(2, progressEvents.size(), "progress listener invoked for each target");

        // 2. RuntimeException in one target never aborts the other
        AdbBeamClient.BatchSummary isolated = AdbBeamClient.sendBeamBatch(
                both,
                "100.78.49.72:41234",
                (target, ep) -> {
                    if (target.host.equals("100.75.31.1")) {
                        throw new RuntimeException("simulated failure");
                    }
                    return new AdbBeamClient.Result(true, 200, true, "Beamed & connected");
                },
                null);
        assertEquals(1, isolated.adbConnectedCount, "exception in one target still delivers to other");
        assertEquals("Beamed 1/2", isolated.summaryMessage, "exception isolation summary");

        // 3. Both connected -> Beamed 2/2
        AdbBeamClient.BatchSummary allOk = AdbBeamClient.sendBeamBatch(
                both,
                "100.78.49.72:41234",
                (target, ep) -> new AdbBeamClient.Result(true, 200, true, "Beamed & connected"),
                null);
        assertTrue(allOk.allConnected && !allOk.adbOffWarning, "allConnected true");
        assertEquals("Beamed 2/2", allOk.summaryMessage, "2/2 summary");

        // 4. Both received but ADB off -> adbOffWarning
        AdbBeamClient.BatchSummary adbOff = AdbBeamClient.sendBeamBatch(
                both,
                "100.78.49.72:41234",
                (target, ep) -> new AdbBeamClient.Result(true, 200, false, "Beamed"),
                null);
        assertTrue(adbOff.anyOk && !adbOff.anyConnected && adbOff.adbOffWarning, "adbOffWarning true");
        assertEquals("Beamed (ADB off)", adbOff.summaryMessage, "adb off summary");

        // 5. Both failed -> Failed (0/2)
        AdbBeamClient.BatchSummary allFail = AdbBeamClient.sendBeamBatch(
                both,
                "100.78.49.72:41234",
                (target, ep) -> new AdbBeamClient.Result(false, 0, false, "Connection timed out"),
                null);
        assertTrue(!allFail.anyOk && !allFail.adbOffWarning, "allFail flags");
        assertEquals("Failed (0/2)", allFail.summaryMessage, "0/2 failure summary");

        // 6. Single target preserves legacy summary messages
        AdbBeamClient.BatchSummary singleFail = AdbBeamClient.sendBeamBatch(
                Collections.singletonList(steam),
                "100.78.49.72:41234",
                (target, ep) -> new AdbBeamClient.Result(false, 401, false, "Auth failed (401)"),
                null);
        assertEquals("Auth failed (401)", singleFail.summaryMessage, "single target keeps exact error");
    }

    private static void testBatchDualSocketEndToEnd() throws Exception {
        String token2 = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
        AtomicReference<String> sig1 = new AtomicReference<>();
        AtomicReference<String> sig2 = new AtomicReference<>();
        AtomicReference<String> nonce1 = new AtomicReference<>();
        AtomicReference<String> nonce2 = new AtomicReference<>();

        try (ServerSocket s1 = new ServerSocket(0, 4, InetAddress.getByAddress(LOOPBACK));
             ServerSocket s2 = new ServerSocket(0, 4, InetAddress.getByAddress(LOOPBACK))) {
            int p1 = s1.getLocalPort();
            int p2 = s2.getLocalPort();

            Thread t1 = new Thread(() -> {
                try (Socket sock = s1.accept()) {
                    ParsedRequest req = readHttpRequest(sock.getInputStream());
                    sig1.set(req.headers.get("x-beam-signature"));
                    nonce1.set(req.headers.get("x-beam-nonce"));
                    String expected = AdbBeamPolicy.computeSignatureHex(
                            VALID_TOKEN,
                            Long.parseLong(req.headers.get("x-beam-timestamp")),
                            req.headers.get("x-beam-nonce"),
                            req.body);
                    if (expected.equals(req.headers.get("x-beam-signature"))) {
                        writeHttpResponse(sock.getOutputStream(), "200 OK",
                                "{\"ok\":true,\"endpoint\":\"100.78.49.72:41234\",\"adb_connected\":true}");
                    } else {
                        writeHttpResponse(sock.getOutputStream(), "401 Unauthorized", "{\"ok\":false}");
                    }
                } catch (IOException ignored) {
                }
            });
            Thread t2 = new Thread(() -> {
                try (Socket sock = s2.accept()) {
                    ParsedRequest req = readHttpRequest(sock.getInputStream());
                    sig2.set(req.headers.get("x-beam-signature"));
                    nonce2.set(req.headers.get("x-beam-nonce"));
                    String expected = AdbBeamPolicy.computeSignatureHex(
                            token2,
                            Long.parseLong(req.headers.get("x-beam-timestamp")),
                            req.headers.get("x-beam-nonce"),
                            req.body);
                    if (expected.equals(req.headers.get("x-beam-signature"))) {
                        writeHttpResponse(sock.getOutputStream(), "200 OK",
                                "{\"ok\":true,\"endpoint\":\"100.78.49.72:41234\",\"adb_connected\":true}");
                    } else {
                        writeHttpResponse(sock.getOutputStream(), "401 Unauthorized", "{\"ok\":false}");
                    }
                } catch (IOException ignored) {
                }
            });
            t1.start();
            t2.start();

            List<AdbBeamPolicy.Target> targets = Arrays.asList(
                    new AdbBeamPolicy.Target("steammachine", "100.75.31.1", p1, VALID_TOKEN),
                    new AdbBeamPolicy.Target("elitedesk-server", "100.109.161.82", p2, token2));
            AdbBeamClient.BatchSummary summary = AdbBeamClient.sendBeamBatch(
                    targets,
                    "100.78.49.72:41234",
                    (target, ep) -> AdbBeamClient.sendBeam(
                            target.host,
                            target.port,
                            target.token,
                            ep,
                            LOOPBACK,
                            1700000000L,
                            target.host.equals("100.75.31.1")
                                    ? "11111111111111111111111111111111"
                                    : "22222222222222222222222222222222",
                            2000,
                            2000),
                    null);
            t1.join(3000);
            t2.join(3000);

            assertTrue(summary.allConnected, "dual socket batch both connected");
            assertEquals("Beamed 2/2", summary.summaryMessage, "dual socket summary 2/2");
            assertTrue(sig1.get() != null && sig2.get() != null && !sig1.get().equals(sig2.get()),
                    "each target signed independently with its own secret");
            assertTrue(nonce1.get() != null && !nonce1.get().equals(nonce2.get()),
                    "distinct nonces sent to each target");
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
