package com.epod.utilities;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure Java 11 zero-dependency unit test suite for FileTransferServer and QrEncoder.
 */
public final class FileTransferCoreTest {

    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        testPathTraversalAndSymlinkEscape();
        testAuthAndRateLimiting();
        testUploadDownloadRangeMkdirDeleteList();
        testTextDropAndSizeLimit();
        testQrEncoder();
        System.out.println("ALL " + passed + " TESTS PASSED");
    }

    private static void testPathTraversalAndSymlinkEscape() throws Exception {
        Path tempParent = Files.createTempDirectory("ft-sec-test-");
        File rootDir = new File(tempParent.toFile(), "root");
        File outsideDir = new File(tempParent.toFile(), "outside");
        assertTrue(rootDir.mkdir(), "mkdir root");
        assertTrue(outsideDir.mkdir(), "mkdir outside");
        File secretFile = new File(outsideDir, "secret.txt");
        writeBytes(secretFile, "top-secret".getBytes(StandardCharsets.UTF_8));

        // Create a symlink inside root pointing to outsideDir/secret.txt
        Path symlinkPath = new File(rootDir, "escape.txt").toPath();
        Files.createSymbolicLink(symlinkPath, secretFile.toPath());

        FileTransferServer server = new FileTransferServer(rootDir, 0, null, null);
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getPort();

            // Direct ../ traversal
            HttpResult r1 = request("GET", base + "/api/list?path=../outside", null, null, null);
            assertEquals(403, r1.status, "../ list traversal must return 403");

            // URL-encoded %2e%2e traversal
            HttpResult r2 = request("GET", base + "/api/download?path=%2e%2e/outside/secret.txt", null, null, null);
            assertEquals(403, r2.status, "%2e%2e download traversal must return 403");

            // Null byte injection
            HttpResult r3 = request("GET", base + "/api/list?path=foo%00bar", null, null, null);
            assertEquals(403, r3.status, "null byte path must return 403");

            // Symlink escape
            HttpResult r4 = request("GET", base + "/api/download?path=escape.txt", null, null, null);
            assertEquals(403, r4.status, "symlink escape download must return 403");

            // Root delete attempts
            HttpResult r5 = request("POST", base + "/api/delete", "application/json",
                    "{\"path\":\"\"}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(403, r5.status, "deleting empty root path must return 403");

            HttpResult r6 = request("POST", base + "/api/delete", "application/json",
                    "{\"path\":\"/\"}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(403, r6.status, "deleting '/' root path must return 403");

            assertTrue(rootDir.exists() && rootDir.isDirectory(), "rootDir must still exist");
        } finally {
            server.stop();
            deleteTree(tempParent.toFile());
        }
        pass("testPathTraversalAndSymlinkEscape");
    }

    private static void testAuthAndRateLimiting() throws Exception {
        Path tempRoot = Files.createTempDirectory("ft-auth-test-");
        FileTransferServer server = new FileTransferServer(tempRoot.toFile(), 0, "4829", null);
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getPort();

            // Unauthenticated /api/list -> 401
            HttpResult unauth = request("GET", base + "/api/list", null, null, null);
            assertEquals(401, unauth.status, "unauthenticated /api/list must return 401");

            // GET / serves PIN gate when locked and unauthenticated
            HttpResult rootPage = request("GET", base + "/", null, null, null);
            assertEquals(200, rootPage.status, "GET / must return 200");
            assertTrue(rootPage.bodyString().contains("pinView"), "GET / should include PIN view");

            // 5 wrong PIN attempts -> 403 each
            for (int i = 1; i <= 5; i++) {
                HttpResult bad = request("POST", base + "/api/auth", "application/json",
                        "{\"pin\":\"0000\"}".getBytes(StandardCharsets.UTF_8), null);
                assertEquals(403, bad.status, "wrong PIN attempt " + i + " must return 403");
            }

            // 6th wrong PIN -> 429 Too Many Requests with Retry-After
            HttpResult throttled = request("POST", base + "/api/auth", "application/json",
                    "{\"pin\":\"0000\"}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(429, throttled.status, "6th wrong PIN must return 429");
            String retryAfter = throttled.header("Retry-After");
            assertTrue(retryAfter != null && !retryAfter.isEmpty(), "429 must include Retry-After header");

            // Reset PIN (clears rate-limit bucket) and test valid PIN login
            server.setPin("4829");
            HttpResult okAuth = request("POST", base + "/api/auth", "application/json",
                    "{\"pin\":\"4829\"}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(200, okAuth.status, "valid PIN must return 200");
            String setCookie = okAuth.header("Set-Cookie");
            assertTrue(setCookie != null, "valid PIN must return Set-Cookie");
            assertTrue(setCookie.contains("epod_ft_session="), "Set-Cookie must set epod_ft_session");
            assertTrue(setCookie.contains("HttpOnly"), "Set-Cookie must include HttpOnly");
            assertTrue(setCookie.contains("SameSite=Strict"), "Set-Cookie must include SameSite=Strict");

            String cookiePair = setCookie.split(";")[0].trim();

            // Authenticated /api/list -> 200
            HttpResult authedList = request("GET", base + "/api/list", null, null,
                    Map.of("Cookie", cookiePair));
            assertEquals(200, authedList.status, "authenticated /api/list must return 200");
            assertEquals("nosniff", authedList.header("X-Content-Type-Options"), "nosniff header required");
            assertEquals("no-store", authedList.header("Cache-Control"), "no-store required on /api/*");
        } finally {
            server.stop();
            deleteTree(tempRoot.toFile());
        }
        pass("testAuthAndRateLimiting");
    }

    private static void testUploadDownloadRangeMkdirDeleteList() throws Exception {
        Path tempRoot = Files.createTempDirectory("ft-ops-test-");
        File root = tempRoot.toFile();
        assertTrue(new File(root, "Download").mkdir(), "create Download dir");

        FileTransferServer server = new FileTransferServer(root, 0, null, null);
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getPort();

            // 1. Upload hello.txt
            byte[] payload1 = "0123456789abcdef".getBytes(StandardCharsets.UTF_8);
            HttpResult up1 = request("POST", base + "/api/upload?path=Download&name=hello.txt",
                    "application/octet-stream", payload1, null);
            assertEquals(200, up1.status, "upload hello.txt");
            assertTrue(up1.bodyString().contains("\"name\":\"hello.txt\""), "first upload keeps name");

            // 2. Upload colliding hello.txt -> hello (1).txt
            byte[] payload2 = "second-version".getBytes(StandardCharsets.UTF_8);
            HttpResult up2 = request("POST", base + "/api/upload?path=Download&name=hello.txt",
                    "application/octet-stream", payload2, null);
            assertEquals(200, up2.status, "colliding upload succeeds");
            assertTrue(up2.bodyString().contains("\"name\":\"hello (1).txt\""), "collision auto-renames to hello (1).txt");

            // 3. Upload large binary payload (> 64 KB to exercise multi-chunk streaming)
            byte[] bigBin = new byte[150_000];
            for (int i = 0; i < bigBin.length; i++) {
                bigBin[i] = (byte) ((i * 31 + 7) & 0xFF);
            }
            HttpResult upBig = request("POST", base + "/api/upload?path=Download&name=bin.dat",
                    "application/octet-stream", bigBin, null);
            assertEquals(200, upBig.status, "large binary upload succeeds");

            // 4. Download full binary and verify byte-for-byte equality
            HttpResult dlBig = request("GET", base + "/api/download?path=Download/bin.dat", null, null, null);
            assertEquals(200, dlBig.status, "full download returns 200");
            assertEquals("bytes", dlBig.header("Accept-Ranges"), "Accept-Ranges must be bytes");
            assertTrue(Arrays.equals(bigBin, dlBig.body), "downloaded binary must match uploaded bytes");

            // 5. Download with Range: bytes=2-5 -> 206 Partial Content ("2345")
            HttpResult dlRange = request("GET", base + "/api/download?path=Download/hello.txt",
                    null, null, Map.of("Range", "bytes=2-5"));
            assertEquals(206, dlRange.status, "range download must return 206");
            assertEquals("bytes 2-5/16", dlRange.header("Content-Range"), "Content-Range header mismatch");
            assertEquals("2345", dlRange.bodyString(), "range payload must match bytes 2..5");

            // 6. Mkdir nested folder + file with quotes/special chars for JSON escaping & sorting
            HttpResult mk1 = request("POST", base + "/api/mkdir", "application/json",
                    "{\"path\":\"Download\",\"name\":\"zeta_dir\"}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(200, mk1.status, "mkdir zeta_dir");

            HttpResult mk2 = request("POST", base + "/api/mkdir", "application/json",
                    "{\"path\":\"Download/zeta_dir\",\"name\":\"nested\"}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(200, mk2.status, "mkdir nested");

            HttpResult upSpecial = request("POST",
                    base + "/api/upload?path=Download&name=quote%22%3Ctag%3E.txt",
                    "application/octet-stream", "hi".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(200, upSpecial.status, "upload special char filename");

            // 7. List Download: verify defaultPath, dirs-first sorting, JSON escaping
            HttpResult listRes = request("GET", base + "/api/list?path=Download", null, null, null);
            assertEquals(200, listRes.status, "list Download");
            String listJson = listRes.bodyString();
            assertTrue(listJson.contains("\"defaultPath\":\"Download\""), "defaultPath should be Download");
            int dirIdx = listJson.indexOf("\"name\":\"zeta_dir\"");
            int fileIdx = listJson.indexOf("\"name\":\"bin.dat\"");
            assertTrue(dirIdx > 0 && fileIdx > dirIdx, "directories must sort before files");
            assertTrue(listJson.contains("quote\\\"\\u003ctag\\u003e.txt"),
                    "JSON must escape quotes and angle brackets: " + listJson);

            // 8. Delete single file and non-empty nested folder
            HttpResult delFile = request("POST", base + "/api/delete", "application/json",
                    "{\"path\":\"Download/hello (1).txt\"}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(200, delFile.status, "delete file");
            assertTrue(!new File(root, "Download/hello (1).txt").exists(), "deleted file must be gone");

            // Put a file inside nested folder before deleting parent
            writeBytes(new File(root, "Download/zeta_dir/nested/deep.txt"), "deep".getBytes(StandardCharsets.UTF_8));
            HttpResult delDir = request("POST", base + "/api/delete", "application/json",
                    "{\"path\":\"Download/zeta_dir\"}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(200, delDir.status, "recursive folder delete");
            assertTrue(!new File(root, "Download/zeta_dir").exists(), "deleted nested folder must be gone");
        } finally {
            server.stop();
            deleteTree(tempRoot.toFile());
        }
        pass("testUploadDownloadRangeMkdirDeleteList");
    }

    private static void testTextDropAndSizeLimit() throws Exception {
        Path tempRoot = Files.createTempDirectory("ft-text-test-");
        AtomicInteger activityCount = new AtomicInteger(0);
        AtomicReference<String> shared = new AtomicReference<>("initial-device-text");

        FileTransferServer server = new FileTransferServer(tempRoot.toFile(), 0, null,
                new FileTransferServer.Callback() {
                    @Override
                    public void onActivity() {
                        activityCount.incrementAndGet();
                    }

                    @Override
                    public void onTextDropReceived(String text) {
                        shared.set(text);
                    }

                    @Override
                    public String getSharedText() {
                        return shared.get();
                    }
                });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getPort();

            // GET initial text
            HttpResult get1 = request("GET", base + "/api/text", null, null, null);
            assertEquals(200, get1.status, "GET /api/text");
            assertTrue(get1.bodyString().contains("initial-device-text"), "GET /api/text returns callback text");

            // POST new text
            HttpResult post1 = request("POST", base + "/api/text", "application/json",
                    "{\"text\":\"Hello Kompakt!\\nLine 2\"}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(200, post1.status, "POST /api/text");
            assertEquals("Hello Kompakt!\nLine 2", shared.get(), "callback must receive posted text");

            // GET updated text
            HttpResult get2 = request("GET", base + "/api/text", null, null, null);
            assertEquals(200, get2.status, "GET /api/text after POST");
            assertTrue(get2.bodyString().contains("Hello Kompakt!\\nLine 2"), "GET returns updated text");

            // POST > 64 KB -> 413 Payload Too Large
            byte[] oversized = new byte[64 * 1024 + 100];
            Arrays.fill(oversized, (byte) 'A');
            HttpResult tooBig = request("POST", base + "/api/text", "text/plain", oversized, null);
            assertEquals(413, tooBig.status, "oversized /api/text must return 413");

            assertTrue(activityCount.get() >= 4, "onActivity callback must be invoked on requests");
        } finally {
            server.stop();
            deleteTree(tempRoot.toFile());
        }
        pass("testTextDropAndSizeLimit");
    }

    private static void testQrEncoder() {
        String shortUrl = "http://192.168.1.42:8080";
        String wifiStr = "WIFI:T:WPA;S:KompaktHotspot;P:94827163;;";
        StringBuilder longSb = new StringBuilder();
        for (int i = 0; i < 130; i++) {
            longSb.append((char) ('a' + (i % 26)));
        }
        String longV7Plus = longSb.toString();

        verifyQrMatrix(QrEncoder.encode(shortUrl), 1, 10, "shortUrl");
        verifyQrMatrix(QrEncoder.encode(wifiStr), 1, 10, "wifiStr");
        verifyQrMatrix(QrEncoder.encode(longV7Plus), 7, 10, "longV7Plus");

        pass("testQrEncoder");
    }

    private static void verifyQrMatrix(boolean[][] m, int minVersion, int maxVersion, String label) {
        assertTrue(m != null && m.length > 0, label + ": non-null matrix");
        int n = m.length;
        for (int y = 0; y < n; y++) {
            assertEquals(n, m[y].length, label + ": square row " + y);
        }
        assertTrue((n - 21) % 4 == 0, label + ": valid QR dimension " + n);
        int version = (n - 17) / 4;
        assertTrue(version >= minVersion && version <= maxVersion,
                label + ": version " + version + " in [" + minVersion + "," + maxVersion + "]");

        // Verify 7x7 finder patterns in all 3 corners
        verifyFinder(m, 0, 0, label + " top-left");
        verifyFinder(m, n - 7, 0, label + " top-right");
        verifyFinder(m, 0, n - 7, label + " bottom-left");

        // Verify dark module at (x=8, y=n-8)
        assertTrue(m[n - 8][8], label + ": dark module at (8, n-8)");

        // Verify matrix has both dark and light modules
        int dark = 0;
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                if (m[y][x]) dark++;
            }
        }
        assertTrue(dark > 0 && dark < n * n, label + ": non-trivial dark/light balance");
    }

    private static void verifyFinder(boolean[][] m, int ox, int oy, String label) {
        for (int dy = 0; dy < 7; dy++) {
            for (int dx = 0; dx < 7; dx++) {
                int dist = Math.max(Math.abs(dx - 3), Math.abs(dy - 3));
                boolean expected = (dist != 2);
                assertEquals(expected, m[oy + dy][ox + dx],
                        label + " finder mismatch at (" + dx + "," + dy + ")");
            }
        }
    }

    // ==================== Test Helpers ====================

    private static final class HttpResult {
        final int status;
        final Map<String, List<String>> headers;
        final byte[] body;

        HttpResult(int status, Map<String, List<String>> headers, byte[] body) {
            this.status = status;
            this.headers = headers;
            this.body = body;
        }

        String bodyString() {
            return new String(body, StandardCharsets.UTF_8);
        }

        String header(String name) {
            for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(name) && !e.getValue().isEmpty()) {
                    return e.getValue().get(0);
                }
            }
            return null;
        }
    }

    private static HttpResult request(
            String method, String urlStr, String contentType, byte[] body, Map<String, String> extraHeaders)
            throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod(method);
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);
        if (contentType != null) {
            conn.setRequestProperty("Content-Type", contentType);
        }
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        if (body != null) {
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(body.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
            }
        }
        int status = conn.getResponseCode();
        InputStream is = (status >= 400) ? conn.getErrorStream() : conn.getInputStream();
        byte[] respBytes = readAll(is);
        Map<String, List<String>> hdrs = conn.getHeaderFields();
        conn.disconnect();
        return new HttpResult(status, hdrs, respBytes);
    }

    private static byte[] readAll(InputStream is) throws IOException {
        if (is == null) {
            return new byte[0];
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) {
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

    private static void writeBytes(File f, byte[] data) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
        }
    }

    private static void deleteTree(File f) {
        if (f == null || (!f.exists() && !Files.isSymbolicLink(f.toPath()))) {
            return;
        }
        if (!Files.isSymbolicLink(f.toPath()) && f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    deleteTree(k);
                }
            }
        }
        f.delete();
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Assertion failed: " + msg);
        }
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("Assertion failed: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void pass(String name) {
        passed++;
        System.out.println("PASS: " + name);
    }
}
