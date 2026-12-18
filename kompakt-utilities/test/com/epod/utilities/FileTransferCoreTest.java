package com.epod.utilities;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Pure Java 11 zero-dependency unit test suite for FileTransferServer and QrEncoder.
 */
public final class FileTransferCoreTest {

    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        testPathTraversalAndSymlinkEscape();
        testAuthAndRateLimiting();
        testUploadDownloadRangeMkdirDeleteList();
        testDownloadZipAndSpaFeatures();
        testThumbEndpointAndInlineDownload();
        testTextDropAndSizeLimit();
        testHostAndOriginCsrfGuards();
        testHeaderDeadlineAndStopClosesActiveSockets();
        testZipDuplicateEntryAndChunkedCloseNoTerminator();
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

        // Create a symlink inside root pointing to outsideDir/secret.txt and a symlink dir pointing to outsideDir
        Path symlinkPath = new File(rootDir, "escape.txt").toPath();
        Files.createSymbolicLink(symlinkPath, secretFile.toPath());
        Path symlinkDirPath = new File(rootDir, "escapeDir").toPath();
        Files.createSymbolicLink(symlinkDirPath, outsideDir.toPath());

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

            // Symlink escape download & list
            HttpResult r4 = request("GET", base + "/api/download?path=escape.txt", null, null, null);
            assertEquals(403, r4.status, "symlink escape download must return 403");

            HttpResult r4Dir = request("GET", base + "/api/list?path=escapeDir", null, null, null);
            assertEquals(403, r4Dir.status, "symlink escape list must return 403");

            // Upload & mkdir through escaping symlink directory must return 403
            HttpResult r4Upload = request("POST", base + "/api/upload?path=escapeDir&name=pwn.txt",
                    "application/octet-stream", "pwn".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(403, r4Upload.status, "upload through escaping symlink dir must return 403");
            assertTrue(!new File(outsideDir, "pwn.txt").exists(), "pwn.txt must not be created outside root");

            HttpResult r4Mkdir = request("POST", base + "/api/mkdir", "application/json",
                    "{\"path\":\"escapeDir\",\"name\":\"pwn_sub\"}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(403, r4Mkdir.status, "mkdir through escaping symlink dir must return 403");
            assertTrue(!new File(outsideDir, "pwn_sub").exists(), "pwn_sub must not be created outside root");

            HttpResult r4DelThrough = request("POST", base + "/api/delete", "application/json",
                    "{\"path\":\"escapeDir/secret.txt\"}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(403, r4DelThrough.status, "delete through escaping symlink dir must return 403");
            assertTrue(secretFile.exists(), "secret.txt must not be deleted through symlink dir");

            // Deleting a symlink removes only the symlink and preserves the external target
            HttpResult r4DelFile = request("POST", base + "/api/delete", "application/json",
                    "{\"path\":\"escape.txt\"}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(200, r4DelFile.status, "deleting symlink file inside root must return 200");
            assertTrue(!Files.isSymbolicLink(symlinkPath) && !symlinkPath.toFile().exists(),
                    "escape.txt symlink must be removed");
            assertTrue(secretFile.exists(), "external target secret.txt must remain intact");
            assertEquals("top-secret", new String(Files.readAllBytes(secretFile.toPath()), StandardCharsets.UTF_8),
                    "external target content must remain intact");

            HttpResult r4DelDir = request("POST", base + "/api/delete", "application/json",
                    "{\"path\":\"escapeDir\"}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(200, r4DelDir.status, "deleting symlink dir inside root must return 200");
            assertTrue(!Files.isSymbolicLink(symlinkDirPath) && !symlinkDirPath.toFile().exists(),
                    "escapeDir symlink must be removed");
            assertTrue(outsideDir.exists() && secretFile.exists(), "external directory and files must remain intact");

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

            // Unauthenticated /api/* endpoints -> 401
            assertEquals(401, request("GET", base + "/api/list", null, null, null).status,
                    "unauthenticated /api/list must return 401");
            assertEquals(401, request("GET", base + "/api/download?path=foo.txt", null, null, null).status,
                    "unauthenticated /api/download must return 401");
            assertEquals(401, request("GET", base + "/api/thumb?path=photo.jpg", null, null, null).status,
                    "unauthenticated /api/thumb must return 401");
            assertEquals(401, request("POST", base + "/api/upload?path=&name=foo.txt", "application/octet-stream",
                    "hi".getBytes(StandardCharsets.UTF_8), null).status,
                    "unauthenticated /api/upload must return 401");
            assertEquals(401, request("POST", base + "/api/mkdir", "application/json",
                    "{\"path\":\"\",\"name\":\"dir\"}".getBytes(StandardCharsets.UTF_8), null).status,
                    "unauthenticated /api/mkdir must return 401");
            assertEquals(401, request("POST", base + "/api/delete", "application/json",
                    "{\"path\":\"foo.txt\"}".getBytes(StandardCharsets.UTF_8), null).status,
                    "unauthenticated /api/delete must return 401");
            assertEquals(401, request("POST", base + "/api/download-zip", "application/json",
                    "{\"paths\":[\"foo.txt\"]}".getBytes(StandardCharsets.UTF_8), null).status,
                    "unauthenticated /api/download-zip must return 401");
            assertEquals(401, request("GET", base + "/api/text", null, null, null).status,
                    "unauthenticated GET /api/text must return 401");
            assertEquals(401, request("POST", base + "/api/text", "application/json",
                    "{\"text\":\"hi\"}".getBytes(StandardCharsets.UTF_8), null).status,
                    "unauthenticated POST /api/text must return 401");

            // GET / serves PIN gate when locked and unauthenticated
            HttpResult rootPage = request("GET", base + "/", null, null, null);
            assertEquals(200, rootPage.status, "GET / must return 200");
            String unauthHtml = rootPage.bodyString();
            assertTrue(unauthHtml.contains("<div id=\"pinView\" class=\"\">"),
                    "unauthenticated GET / must show pinView");
            assertTrue(unauthHtml.contains("<div id=\"appView\" class=\"hidden\">"),
                    "unauthenticated GET / must hide appView");
            assertTrue(unauthHtml.contains("var authed = false;"),
                    "unauthenticated GET / must set authed = false");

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

            // Authenticated GET / serves unlocked appView
            HttpResult authedPage = request("GET", base + "/", null, null, Map.of("Cookie", cookiePair));
            assertEquals(200, authedPage.status, "authenticated GET / must return 200");
            String authedHtml = authedPage.bodyString();
            assertTrue(authedHtml.contains("<div id=\"pinView\" class=\"hidden\">"),
                    "authenticated GET / must hide pinView");
            assertTrue(authedHtml.contains("<div id=\"appView\" class=\"\">"),
                    "authenticated GET / must show appView");
            assertTrue(authedHtml.contains("var authed = true;"),
                    "authenticated GET / must set authed = true");

            // Authenticated /api/list -> 200
            HttpResult authedList = request("GET", base + "/api/list", null, null,
                    Map.of("Cookie", cookiePair));
            assertEquals(200, authedList.status, "authenticated /api/list must return 200");
            assertEquals("nosniff", authedList.header("X-Content-Type-Options"), "nosniff header required");
            assertEquals("no-store", authedList.header("Cache-Control"), "no-store required on /api/*");

            // Changing PIN invalidates existing session cookies
            server.setPin("9999");
            HttpResult afterPinChange = request("GET", base + "/api/list", null, null,
                    Map.of("Cookie", cookiePair));
            assertEquals(401, afterPinChange.status, "server.setPin must invalidate existing session cookies");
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

            // 5b. Open-ended Range: bytes=2-
            HttpResult dlOpen = request("GET", base + "/api/download?path=Download/hello.txt",
                    null, null, Map.of("Range", "bytes=2-"));
            assertEquals(206, dlOpen.status, "open-ended range download must return 206");
            assertEquals("bytes 2-15/16", dlOpen.header("Content-Range"), "open-ended Content-Range mismatch");
            assertEquals("23456789abcdef", dlOpen.bodyString(), "open-ended range payload mismatch");

            // 5c. Suffix Range: bytes=-4
            HttpResult dlSuffix = request("GET", base + "/api/download?path=Download/hello.txt",
                    null, null, Map.of("Range", "bytes=-4"));
            assertEquals(206, dlSuffix.status, "suffix range download must return 206");
            assertEquals("bytes 12-15/16", dlSuffix.header("Content-Range"), "suffix Content-Range mismatch");
            assertEquals("cdef", dlSuffix.bodyString(), "suffix range payload mismatch");

            // 5d. Out-of-bounds / invalid Range -> 416 Range Not Satisfiable
            HttpResult dl416 = request("GET", base + "/api/download?path=Download/hello.txt",
                    null, null, Map.of("Range", "bytes=100-200"));
            assertEquals(416, dl416.status, "out-of-bounds range must return 416");
            assertEquals("bytes */16", dl416.header("Content-Range"), "416 Content-Range mismatch");

            HttpResult dl416Inv = request("GET", base + "/api/download?path=Download/hello.txt",
                    null, null, Map.of("Range", "bytes=5-2"));
            assertEquals(416, dl416Inv.status, "inverted range must return 416");
            assertEquals("bytes */16", dl416Inv.header("Content-Range"), "416 inverted Content-Range mismatch");

            // 5e. Chunked upload (Transfer-Encoding: chunked)
            byte[] chunkedPayload = new byte[2500];
            for (int i = 0; i < chunkedPayload.length; i++) {
                chunkedPayload[i] = (byte) ((i * 17 + 3) & 0xFF);
            }
            HttpResult upChunked = requestWithChunkSize("POST", base + "/api/upload?path=Download&name=chunked.bin",
                    "application/octet-stream", chunkedPayload, null, 64);
            assertEquals(200, upChunked.status, "chunked upload must return 200");
            HttpResult dlChunked = request("GET", base + "/api/download?path=Download/chunked.bin", null, null, null);
            assertEquals(200, dlChunked.status, "chunked file download must return 200");
            assertTrue(Arrays.equals(chunkedPayload, dlChunked.body), "chunked upload bytes must match");

            // 5f. 0-byte file upload & download (+ 416 on range)
            HttpResult upZero = request("POST", base + "/api/upload?path=Download&name=empty.txt",
                    "application/octet-stream", new byte[0], null);
            assertEquals(200, upZero.status, "0-byte upload must return 200");
            HttpResult dlZero = request("GET", base + "/api/download?path=Download/empty.txt", null, null, null);
            assertEquals(200, dlZero.status, "0-byte download must return 200");
            assertEquals("0", dlZero.header("Content-Length"), "0-byte Content-Length must be 0");
            assertEquals(0, dlZero.body.length, "0-byte download body must be empty");
            HttpResult dlZeroRange = request("GET", base + "/api/download?path=Download/empty.txt",
                    null, null, Map.of("Range", "bytes=0-0"));
            assertEquals(416, dlZeroRange.status, "range on 0-byte file must return 416");
            assertEquals("bytes */0", dlZeroRange.header("Content-Range"), "0-byte 416 Content-Range mismatch");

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

            // 7. List Download: verify defaultPath is root (""), dirs-first sorting, JSON escaping
            HttpResult listRes = request("GET", base + "/api/list?path=Download", null, null, null);
            assertEquals(200, listRes.status, "list Download");
            String listJson = listRes.bodyString();
            assertTrue(listJson.contains("\"defaultPath\":\"\""), "defaultPath should be empty root");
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

    private static void testDownloadZipAndSpaFeatures() throws Exception {
        Path tempParent = Files.createTempDirectory("ft-zip-test-");
        File root = new File(tempParent.toFile(), "root");
        File outside = new File(tempParent.toFile(), "outside");
        assertTrue(root.mkdir(), "mkdir root");
        assertTrue(outside.mkdir(), "mkdir outside");

        File secret = new File(outside, "secret.txt");
        writeBytes(secret, "outside-secret".getBytes(StandardCharsets.UTF_8));

        File topFile = new File(root, "alpha.txt");
        writeBytes(topFile, "alpha-content".getBytes(StandardCharsets.UTF_8));

        File folder = new File(root, "docs");
        File sub = new File(folder, "nested");
        assertTrue(sub.mkdirs(), "mkdirs docs/nested");
        writeBytes(new File(folder, "readme.md"), "# readme\n".getBytes(StandardCharsets.UTF_8));
        writeBytes(new File(sub, "data.bin"), new byte[]{1, 2, 3, 4, 5});

        // Escaping symlink at top level and inside folder + internal directory loop inside folder
        Files.createSymbolicLink(new File(root, "escapeTop.txt").toPath(), secret.toPath());
        Files.createSymbolicLink(new File(folder, "escapeInner.txt").toPath(), secret.toPath());
        Files.createSymbolicLink(new File(sub, "loop").toPath(), folder.toPath());

        FileTransferServer server = new FileTransferServer(root, 0, null, null);
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getPort();

            // 1. Verify updated SPA HTML
            HttpResult spaRes = request("GET", base + "/", null, null, null);
            assertEquals(200, spaRes.status, "GET / must return 200");
            String html = spaRes.bodyString();
            assertTrue(html.contains("id=\"clipboardBtn\"") && html.contains("id=\"uploadBtn\"")
                            && html.contains("id=\"refreshBtn\""),
                    "SPA must contain #clipboardBtn, #uploadBtn, and #refreshBtn");
            int clipboardIdx = html.indexOf("id=\"clipboardBtn\"");
            int uploadIdx = html.indexOf("id=\"uploadBtn\"");
            int refreshIdx = html.indexOf("id=\"refreshBtn\"");
            assertTrue(html.indexOf("<svg", clipboardIdx) > clipboardIdx && html.indexOf("<svg", clipboardIdx) < uploadIdx,
                    "#clipboardBtn must contain inline <svg>");
            assertTrue(html.indexOf("<svg", uploadIdx) > uploadIdx && html.indexOf("<svg", uploadIdx) < refreshIdx,
                    "#uploadBtn must contain inline <svg>");
            assertTrue(html.indexOf("<svg", refreshIdx) > refreshIdx,
                    "#refreshBtn must contain inline <svg>");
            assertTrue(html.contains("id=\"clipboardModal\"") && html.contains("id=\"closeClipboardBtn\""),
                    "SPA must contain #clipboardModal and #closeClipboardBtn");
            assertTrue(!html.contains("class=\"panel\""), "SPA must NOT contain bottom .panel");
            assertTrue(!html.contains("dropZone"), "SPA must NOT contain dropZone");
            assertTrue(!html.contains("data-jump"), "SPA must NOT contain data-jump quick chips");
            assertTrue(html.contains("selectAll") && html.contains("id=\"normalToolbar\"")
                            && html.contains("id=\"selBar\""),
                    "SPA must contain selectAll, #normalToolbar, and #selBar");
            int toolbarIdx = html.indexOf("class=\"toolbar\"");
            int normalToolbarIdx = html.indexOf("id=\"normalToolbar\"");
            int selBarIdx = html.indexOf("id=\"selBar\"");
            assertTrue(toolbarIdx > 0 && normalToolbarIdx > toolbarIdx && selBarIdx > normalToolbarIdx,
                    "#normalToolbar and #selBar must share the single .toolbar container");
            assertTrue(html.contains("loadText(false)") && html.contains("loadText(true)"),
                    "SPA must silently load text on open and show Loaded only on explicit Load click");
            assertTrue(html.contains("popstate") && html.contains("pushState"),
                    "SPA must contain popstate and pushState history navigation");
            assertTrue(html.contains("data-sort=\"name\"") && html.contains("data-sort=\"size\"")
                            && html.contains("data-sort=\"mtime\""),
                    "SPA must contain sortable Name, Size, and Modified headers");
            assertTrue(html.contains("function setSort(") && html.contains("function sortEntries(")
                            && html.contains("aria-sort="),
                    "SPA must contain client-side sort logic and aria-sort indicators");
            assertTrue(html.contains("id=\"previewModal\"") && html.contains("id=\"prevMediaBtn\"")
                            && html.contains("id=\"nextMediaBtn\""),
                    "SPA must contain #previewModal, #prevMediaBtn, and #nextMediaBtn");
            assertTrue(html.contains("/api/thumb?path=") && html.contains("&inline=1")
                            && html.contains("loading=\"lazy\""),
                    "SPA must contain /api/thumb?path=, &inline=1, and loading=\"lazy\"");
            assertTrue(!html.toLowerCase(java.util.Locale.US).contains("grid"),
                    "SPA must remain list view only without any grid toggle");
            assertTrue(html.contains("table-layout:fixed")
                            && html.contains("overflow-wrap:anywhere")
                            && html.contains("@media (max-width:680px)")
                            && html.contains("entry-row")
                            && html.contains("size-empty"),
                    "SPA must include responsive narrow-screen row layout and safe text wrapping");

            // 2. Security checks on POST /api/download-zip
            assertEquals(403, request("POST", base + "/api/download-zip", "application/json",
                    "{\"paths\":[\"../outside/secret.txt\"]}".getBytes(StandardCharsets.UTF_8), null).status,
                    "../ traversal in download-zip must return 403");
            assertEquals(403, request("POST", base + "/api/download-zip", "application/json",
                    "{\"paths\":[\"\"]}".getBytes(StandardCharsets.UTF_8), null).status,
                    "empty root path in download-zip must return 403");
            assertEquals(403, request("POST", base + "/api/download-zip", "application/json",
                    "{\"paths\":[\"/\"]}".getBytes(StandardCharsets.UTF_8), null).status,
                    "slash root path in download-zip must return 403");
            assertEquals(403, request("POST", base + "/api/download-zip", "application/json",
                    "{\"paths\":[\"escapeTop.txt\"]}".getBytes(StandardCharsets.UTF_8), null).status,
                    "escaping symlink in download-zip must return 403");
            assertEquals(404, request("POST", base + "/api/download-zip", "application/json",
                    "{\"paths\":[\"missing.txt\"]}".getBytes(StandardCharsets.UTF_8), null).status,
                    "missing path in download-zip must return 404");

            // 3. Valid multi-file + nested folder ZIP via form-urlencoded (matching browser <form> POST)
            String formBody = "paths=" + URLEncoder.encode("alpha.txt\r\ndocs", "UTF-8");
            HttpResult zipForm = request("POST", base + "/api/download-zip",
                    "application/x-www-form-urlencoded", formBody.getBytes(StandardCharsets.UTF_8), null);
            assertEquals(200, zipForm.status, "form POST /api/download-zip must return 200");
            assertEquals("application/zip", zipForm.header("Content-Type"), "Content-Type must be application/zip");
            String disp = zipForm.header("Content-Disposition");
            assertTrue(disp != null && disp.contains("kompakt-files.zip"), "Content-Disposition must name kompakt-files.zip");

            Map<String, byte[]> entries = readZipEntries(zipForm.body);
            assertEquals("alpha-content", new String(entries.get("alpha.txt"), StandardCharsets.UTF_8),
                    "alpha.txt content mismatch in zip");
            assertEquals("# readme\n", new String(entries.get("docs/readme.md"), StandardCharsets.UTF_8),
                    "docs/readme.md content mismatch in zip");
            assertTrue(Arrays.equals(new byte[]{1, 2, 3, 4, 5}, entries.get("docs/nested/data.bin")),
                    "docs/nested/data.bin content mismatch in zip");
            assertTrue(!entries.containsKey("docs/escapeInner.txt"),
                    "escaping symlink inside folder must be skipped in zip");

            // 4. Valid multi-file + nested folder ZIP via JSON string array
            HttpResult zipJson = request("POST", base + "/api/download-zip",
                    "application/json", "{\"paths\":[\"alpha.txt\",\"docs\"]}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(200, zipJson.status, "JSON POST /api/download-zip must return 200");
            Map<String, byte[]> jsonEntries = readZipEntries(zipJson.body);
            assertEquals("alpha-content", new String(jsonEntries.get("alpha.txt"), StandardCharsets.UTF_8),
                    "JSON zip alpha.txt mismatch");
            assertEquals("# readme\n", new String(jsonEntries.get("docs/readme.md"), StandardCharsets.UTF_8),
                    "JSON zip docs/readme.md mismatch");
        } finally {
            server.stop();
            deleteTree(tempParent.toFile());
        }
        pass("testDownloadZipAndSpaFeatures");
    }

    private static void testThumbEndpointAndInlineDownload() throws Exception {
        Path tempParent = Files.createTempDirectory("ft-media-test-");
        File root = new File(tempParent.toFile(), "root");
        File outside = new File(tempParent.toFile(), "outside");
        assertTrue(root.mkdir(), "mkdir root");
        assertTrue(outside.mkdir(), "mkdir outside");

        File outsideImg = new File(outside, "secret.jpg");
        writeBytes(outsideImg, new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x00});

        File subDir = new File(root, "media");
        assertTrue(subDir.mkdir(), "mkdir media");
        File jpg = new File(subDir, "photo.jpg");
        File mp4 = new File(subDir, "clip.mp4");
        File mp3 = new File(subDir, "song.mp3");
        File txt = new File(subDir, "notes.txt");
        File htmlFile = new File(subDir, "page.html");
        File svgFile = new File(subDir, "icon.svg");
        writeBytes(jpg, "0123456789abcdef".getBytes(StandardCharsets.UTF_8));
        writeBytes(mp4, "mp4-video-bytes".getBytes(StandardCharsets.UTF_8));
        writeBytes(mp3, "mp3-audio-bytes".getBytes(StandardCharsets.UTF_8));
        writeBytes(txt, "plain-text".getBytes(StandardCharsets.UTF_8));
        writeBytes(htmlFile, "<h1>xss</h1>".getBytes(StandardCharsets.UTF_8));
        writeBytes(svgFile, "<svg></svg>".getBytes(StandardCharsets.UTF_8));

        Files.createSymbolicLink(new File(root, "escape.jpg").toPath(), outsideImg.toPath());

        FileTransferServer server = new FileTransferServer(root, 0, null, null);
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getPort();

            // 1. Null ThumbnailProvider -> 404
            assertEquals(404, request("GET", base + "/api/thumb?path=media/photo.jpg", null, null, null).status,
                    "null ThumbnailProvider must return 404");

            // Install fake ThumbnailProvider capturing requested maxDimPx
            AtomicInteger lastMaxDim = new AtomicInteger(-1);
            byte[] fakeJpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9};
            server.setThumbnailProvider((file, maxDimPx) -> {
                lastMaxDim.set(maxDimPx);
                if ("clip.mp4".equals(file.getName())) {
                    return null;
                }
                return new FileTransferServer.ThumbnailResult(fakeJpeg, "image/jpeg");
            });

            // 2. Missing path -> 400; traversal & escaping symlink -> 403; missing/dir/non-media/null-result -> 404
            assertEquals(400, request("GET", base + "/api/thumb", null, null, null).status,
                    "missing path on /api/thumb must return 400");
            assertEquals(403, request("GET", base + "/api/thumb?path=../outside/secret.jpg", null, null, null).status,
                    "../ traversal on /api/thumb must return 403");
            assertEquals(403, request("GET", base + "/api/thumb?path=escape.jpg", null, null, null).status,
                    "escaping symlink on /api/thumb must return 403");
            assertEquals(404, request("GET", base + "/api/thumb?path=media/missing.jpg", null, null, null).status,
                    "missing file on /api/thumb must return 404");
            assertEquals(404, request("GET", base + "/api/thumb?path=media", null, null, null).status,
                    "directory on /api/thumb must return 404");
            assertEquals(404, request("GET", base + "/api/thumb?path=media/notes.txt", null, null, null).status,
                    "non-media .txt on /api/thumb must return 404");
            assertEquals(404, request("GET", base + "/api/thumb?path=media/page.html", null, null, null).status,
                    "non-media .html on /api/thumb must return 404");
            assertEquals(404, request("GET", base + "/api/thumb?path=media/clip.mp4", null, null, null).status,
                    "provider returning null must return 404");

            // 3. Valid thumbnail request (default s=128) + ETag + Cache-Control
            HttpResult thumbOk = request("GET", base + "/api/thumb?path=media/photo.jpg", null, null, null);
            assertEquals(200, thumbOk.status, "valid /api/thumb must return 200");
            assertEquals(128, lastMaxDim.get(), "default thumbnail size must be 128");
            assertEquals("image/jpeg", thumbOk.header("Content-Type"), "thumb Content-Type must be image/jpeg");
            assertEquals("inline", thumbOk.header("Content-Disposition"), "thumb Content-Disposition must be inline");
            assertEquals("private, max-age=300", thumbOk.header("Cache-Control"), "thumb Cache-Control mismatch");
            String expectedEtag = "\"" + jpg.length() + "-" + jpg.lastModified() + "-128\"";
            assertEquals(expectedEtag, thumbOk.header("ETag"), "thumb ETag mismatch");
            assertTrue(Arrays.equals(fakeJpeg, thumbOk.body), "thumb body bytes mismatch");

            // 4. 304 Not Modified on matching If-None-Match
            HttpResult thumb304 = request("GET", base + "/api/thumb?path=media/photo.jpg",
                    null, null, Map.of("If-None-Match", expectedEtag));
            assertEquals(304, thumb304.status, "matching If-None-Match must return 304");
            assertEquals(expectedEtag, thumb304.header("ETag"), "304 must include ETag");
            assertEquals("private, max-age=300", thumb304.header("Cache-Control"), "304 must include Cache-Control");
            assertEquals(0, thumb304.body.length, "304 must have empty body");

            // 5. Size clamping [32, 320]
            HttpResult thumbLow = request("GET", base + "/api/thumb?path=media/photo.jpg&s=10", null, null, null);
            assertEquals(200, thumbLow.status, "clamped low s must return 200");
            assertEquals(32, lastMaxDim.get(), "s=10 must clamp to 32");
            assertTrue(thumbLow.header("ETag").endsWith("-32\""), "low clamped ETag must reflect 32");

            HttpResult thumbHigh = request("GET", base + "/api/thumb?path=media/photo.jpg&s=999", null, null, null);
            assertEquals(200, thumbHigh.status, "clamped high s must return 200");
            assertEquals(320, lastMaxDim.get(), "s=999 must clamp to 320");
            assertTrue(thumbHigh.header("ETag").endsWith("-320\""), "high clamped ETag must reflect 320");

            // 6. GET /api/download?inline=1 safety and disposition
            HttpResult jpgInline = request("GET", base + "/api/download?path=media/photo.jpg&inline=1", null, null, null);
            assertEquals(200, jpgInline.status, "inline jpg download");
            assertEquals("image/jpeg", jpgInline.header("Content-Type"), "jpg Content-Type");
            assertEquals("inline", jpgInline.header("Content-Disposition"), "jpg with inline=1 must be inline");

            HttpResult mp4Inline = request("GET", base + "/api/download?path=media/clip.mp4&inline=1",
                    null, null, Map.of("Range", "bytes=0-3"));
            assertEquals(206, mp4Inline.status, "inline mp4 range download must return 206");
            assertEquals("video/mp4", mp4Inline.header("Content-Type"), "mp4 Content-Type");
            assertEquals("inline", mp4Inline.header("Content-Disposition"), "mp4 with inline=1 must be inline");
            assertEquals("mp4-", mp4Inline.bodyString(), "mp4 range bytes mismatch");

            HttpResult mp3Inline = request("GET", base + "/api/download?path=media/song.mp3&inline=1", null, null, null);
            assertEquals(200, mp3Inline.status, "inline mp3 download");
            assertEquals("audio/mpeg", mp3Inline.header("Content-Type"), "mp3 Content-Type");
            assertEquals("inline", mp3Inline.header("Content-Disposition"), "mp3 with inline=1 must be inline");

            HttpResult jpgAttach = request("GET", base + "/api/download?path=media/photo.jpg", null, null, null);
            assertEquals(200, jpgAttach.status, "default jpg download");
            assertTrue(jpgAttach.header("Content-Disposition").startsWith("attachment;"),
                    "jpg without inline=1 must use attachment disposition");

            for (String unsafe : new String[]{"media/page.html", "media/icon.svg", "media/notes.txt"}) {
                HttpResult unsafeInline = request("GET",
                        base + "/api/download?path=" + unsafe + "&inline=1", null, null, null);
                assertEquals(200, unsafeInline.status, "download " + unsafe);
                assertTrue(unsafeInline.header("Content-Disposition").startsWith("attachment;"),
                        unsafe + " must ALWAYS use attachment even with inline=1");
            }
        } finally {
            server.stop();
            deleteTree(tempParent.toFile());
        }
        pass("testThumbEndpointAndInlineDownload");
    }

    private static Map<String, byte[]> readZipEntries(byte[] zipBytes) throws IOException {
        Map<String, byte[]> map = new HashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                map.put(entry.getName(), readAll(zis));
                zis.closeEntry();
            }
        }
        return map;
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

        // Boundary checks: empty string (v1), max 213 bytes (v10), >213 bytes & null throw IllegalArgumentException
        verifyQrMatrix(QrEncoder.encode(""), 1, 1, "empty");
        StringBuilder max213 = new StringBuilder(213);
        for (int i = 0; i < 213; i++) {
            max213.append('x');
        }
        verifyQrMatrix(QrEncoder.encode(max213.toString()), 10, 10, "max213");

        boolean threwTooLong = false;
        try {
            QrEncoder.encode(max213.toString() + "y");
        } catch (IllegalArgumentException expected) {
            threwTooLong = true;
        }
        assertTrue(threwTooLong, ">213-byte payload must throw IllegalArgumentException");

        boolean threwNull = false;
        try {
            QrEncoder.encode(null);
        } catch (IllegalArgumentException expected) {
            threwNull = true;
        }
        assertTrue(threwNull, "null payload must throw IllegalArgumentException");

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

    private static void testHostAndOriginCsrfGuards() throws Exception {
        Path tempRoot = Files.createTempDirectory("ft-csrf-test-");
        File root = tempRoot.toFile();
        writeBytes(new File(root, "keep.txt"), "keep-me".getBytes(StandardCharsets.UTF_8));

        FileTransferServer server = new FileTransferServer(root, 0, null, null);
        server.start();
        try {
            int port = server.getPort();
            String base = "http://127.0.0.1:" + port;

            // 1. Arbitrary domain Host header rejected with 403 (DNS rebinding protection)
            String badHostResp = sendRawHttp("127.0.0.1", port,
                    "GET /api/list HTTP/1.1\r\nHost: evil.example:" + port + "\r\nConnection: close\r\n\r\n");
            assertTrue(badHostResp.startsWith("HTTP/1.1 403"),
                    "Arbitrary Host header must return 403, got: " + badHostResp);

            // 2. Wrong port in Host header rejected with 403
            String badPortResp = sendRawHttp("127.0.0.1", port,
                    "GET /api/list HTTP/1.1\r\nHost: 127.0.0.1:9999\r\nConnection: close\r\n\r\n");
            assertTrue(badPortResp.startsWith("HTTP/1.1 403"),
                    "Mismatched port Host header must return 403, got: " + badPortResp);

            // 3. Valid localhost Host header allowed
            String okLocalhost = sendRawHttp("127.0.0.1", port,
                    "GET /api/list HTTP/1.1\r\nHost: localhost:" + port + "\r\nConnection: close\r\n\r\n");
            assertTrue(okLocalhost.startsWith("HTTP/1.1 200"),
                    "localhost Host header must return 200, got: " + okLocalhost);

            // 4. Cross-site Origin on POST /api/delete and /api/text rejected with 403
            String bodyDel = "{\"path\":\"keep.txt\"}";
            String badOriginDel = sendRawHttp("127.0.0.1", port,
                    "POST /api/delete HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nOrigin: http://evil.example\r\nContent-Type: application/json\r\nContent-Length: "
                            + bodyDel.length() + "\r\nConnection: close\r\n\r\n" + bodyDel);
            assertTrue(badOriginDel.startsWith("HTTP/1.1 403"),
                    "Cross-origin POST /api/delete must return 403, got: " + badOriginDel);
            assertTrue(new File(root, "keep.txt").exists(), "keep.txt must not be deleted by cross-origin POST");

            String bodyText = "{\"text\":\"hijacked\"}";
            String badSfsText = sendRawHttp("127.0.0.1", port,
                    "POST /api/text HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nSec-Fetch-Site: cross-site\r\nContent-Type: text/plain\r\nContent-Length: "
                            + bodyText.length() + "\r\nConnection: close\r\n\r\n" + bodyText);
            assertTrue(badSfsText.startsWith("HTTP/1.1 403"),
                    "Sec-Fetch-Site: cross-site POST /api/text must return 403, got: " + badSfsText);

            // 5. Same-origin Origin + Sec-Fetch-Site: same-origin POST succeeds
            String okOriginText = sendRawHttp("127.0.0.1", port,
                    "POST /api/text HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nOrigin: http://127.0.0.1:" + port
                            + "\r\nSec-Fetch-Site: same-origin\r\nContent-Type: application/json\r\nContent-Length: "
                            + bodyText.length() + "\r\nConnection: close\r\n\r\n" + bodyText);
            assertTrue(okOriginText.startsWith("HTTP/1.1 200"),
                    "Same-origin POST /api/text must return 200, got: " + okOriginText);

            // 6. Non-browser client without Origin header still succeeds
            HttpResult cliText = request("GET", base + "/api/text", null, null, null);
            assertEquals(200, cliText.status, "GET /api/text without Origin must return 200");
            assertTrue(cliText.bodyString().contains("hijacked"), "same-origin text update must have persisted");
        } finally {
            server.stop();
            deleteTree(tempRoot.toFile());
        }
        pass("testHostAndOriginCsrfGuards");
    }

    private static void testHeaderDeadlineAndStopClosesActiveSockets() throws Exception {
        Path tempRoot = Files.createTempDirectory("ft-timeout-stop-test-");
        File root = tempRoot.toFile();

        // 1. Wall-clock header deadline terminates Slowloris client dribbling 1 byte every 80ms
        FileTransferServer slowServer = new FileTransferServer(root, 0, null, null);
        slowServer.setHeaderTimeoutMsForTest(250);
        slowServer.start();
        try {
            long startMs = System.currentTimeMillis();
            try (Socket s = new Socket("127.0.0.1", slowServer.getPort())) {
                s.setSoTimeout(3000);
                OutputStream os = s.getOutputStream();
                InputStream is = s.getInputStream();
                os.write("GET /api/list HTTP/1.1\r\n".getBytes(StandardCharsets.ISO_8859_1));
                os.flush();
                // Dribble partial headers without finishing \r\n\r\n; activeRequests must stay 0
                assertEquals(0, slowServer.getActiveRequestCount(),
                        "Incomplete headers must not increment activeRequests");
                long deadline = System.currentTimeMillis() + 3000L;
                boolean closed = false;
                while (System.currentTimeMillis() < deadline) {
                    try {
                        os.write("X-Pad: a\r\n".getBytes(StandardCharsets.ISO_8859_1));
                        os.flush();
                        Thread.sleep(60);
                        if (is.available() > 0 || (System.currentTimeMillis() - startMs > 350 && is.read() == -1)) {
                            closed = true;
                            break;
                        }
                    } catch (IOException expected) {
                        closed = true;
                        break;
                    }
                }
                assertTrue(closed, "Server must close Slowloris socket once header deadline expires");
                long elapsed = System.currentTimeMillis() - startMs;
                assertTrue(elapsed < 2500L, "Header deadline should close promptly, took " + elapsed + "ms");
            }
        } finally {
            slowServer.stop();
        }

        // 2. server.stop() promptly closes an active hanging client socket
        FileTransferServer stopServer = new FileTransferServer(root, 0, null, null);
        stopServer.start();
        try (Socket hanging = new Socket("127.0.0.1", stopServer.getPort())) {
            hanging.setSoTimeout(3000);
            OutputStream os = hanging.getOutputStream();
            // Send valid headers with Content-Length: 10000 and stall body so worker blocks in read()
            String req = "POST /api/text HTTP/1.1\r\nHost: 127.0.0.1:" + stopServer.getPort()
                    + "\r\nContent-Type: text/plain\r\nContent-Length: 10000\r\n\r\npartial";
            os.write(req.getBytes(StandardCharsets.ISO_8859_1));
            os.flush();

            // Wait briefly for worker to enter routeRequest/readBoundedBody
            long waitUntil = System.currentTimeMillis() + 2000L;
            while (stopServer.getActiveRequestCount() == 0 && System.currentTimeMillis() < waitUntil) {
                Thread.sleep(15);
            }
            assertTrue(stopServer.getActiveRequestCount() >= 1, "Hanging POST should be tracked as active");

            long stopStart = System.currentTimeMillis();
            stopServer.stop();
            int readRes = hanging.getInputStream().read();
            long stopElapsed = System.currentTimeMillis() - stopStart;
            assertEquals(-1, readRes, "Hanging client socket must observe EOF immediately after server.stop()");
            assertTrue(stopElapsed < 2000L, "server.stop() should close active socket promptly, took " + stopElapsed + "ms");
        } finally {
            stopServer.stop();
        }

        // 3. server.stop() also closes sockets waiting in the executor queue
        FileTransferServer queuedServer = new FileTransferServer(root, 0, null, null);
        queuedServer.start();
        java.util.List<Socket> sockets = new java.util.ArrayList<>();
        try {
            int port = queuedServer.getPort();
            String partialReq = "POST /api/text HTTP/1.1\r\nHost: 127.0.0.1:" + port
                    + "\r\nContent-Type: text/plain\r\nContent-Length: 10000\r\n\r\npartial";
            // Saturate all 8 workers with hanging active requests
            for (int i = 0; i < 8; i++) {
                Socket s = new Socket("127.0.0.1", port);
                s.setSoTimeout(3000);
                OutputStream os = s.getOutputStream();
                os.write(partialReq.getBytes(StandardCharsets.ISO_8859_1));
                os.flush();
                sockets.add(s);
            }
            long waitWorkers = System.currentTimeMillis() + 2000L;
            while (queuedServer.getActiveRequestCount() < 8 && System.currentTimeMillis() < waitWorkers) {
                Thread.sleep(15);
            }
            assertEquals(8, queuedServer.getActiveRequestCount(), "All 8 workers should be busy");

            // Add 3 more connections that sit in ArrayBlockingQueue
            for (int i = 0; i < 3; i++) {
                Socket q = new Socket("127.0.0.1", port);
                q.setSoTimeout(3000);
                OutputStream os = q.getOutputStream();
                os.write(partialReq.getBytes(StandardCharsets.ISO_8859_1));
                os.flush();
                sockets.add(q);
            }
            // Give acceptLoop a moment to accept and enqueue the queued sockets
            Thread.sleep(50);

            long stopStart = System.currentTimeMillis();
            queuedServer.stop();
            for (int i = 0; i < sockets.size(); i++) {
                int r = sockets.get(i).getInputStream().read();
                assertEquals(-1, r, "Socket " + i + " (active or queued) must observe EOF after stop()");
            }
            long stopElapsed = System.currentTimeMillis() - stopStart;
            assertTrue(stopElapsed < 2000L, "stop() should close active and queued sockets promptly, took " + stopElapsed + "ms");
        } finally {
            queuedServer.stop();
            for (Socket s : sockets) {
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
            deleteTree(tempRoot.toFile());
        }
        pass("testHeaderDeadlineAndStopClosesActiveSockets");
    }

    private static void testZipDuplicateEntryAndChunkedCloseNoTerminator() throws Exception {
        // 1. ChunkedOutputStream.close() without finish() must NOT emit 0\r\n\r\n
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        FileTransferServer.ChunkedOutputStream cos = new FileTransferServer.ChunkedOutputStream(raw);
        cos.write("hello".getBytes(StandardCharsets.UTF_8));
        cos.close();
        String abortedWire = raw.toString(StandardCharsets.ISO_8859_1);
        assertEquals("5\r\nhello\r\n", abortedWire,
                "ChunkedOutputStream.close() without finish() must NOT emit 0\\r\\n\\r\\n");

        cos.finish();
        String finishedWire = raw.toString(StandardCharsets.ISO_8859_1);
        assertEquals("5\r\nhello\r\n0\r\n\r\n", finishedWire,
                "ChunkedOutputStream.finish() must emit 0\\r\\n\\r\\n");

        // 2. ZIP with colliding leaf + containing directory ["a/foo.txt", "b/foo.txt", "b"] succeeds without ZipException
        Path tempRoot = Files.createTempDirectory("ft-zip-dedup-test-");
        File root = tempRoot.toFile();
        File dirA = new File(root, "a");
        File dirB = new File(root, "b");
        assertTrue(dirA.mkdir() && dirB.mkdir(), "mkdir a and b");
        writeBytes(new File(dirA, "foo.txt"), "from-a".getBytes(StandardCharsets.UTF_8));
        writeBytes(new File(dirB, "foo.txt"), "from-b".getBytes(StandardCharsets.UTF_8));
        writeBytes(new File(dirB, "bar.txt"), "bar-in-b".getBytes(StandardCharsets.UTF_8));

        FileTransferServer server = new FileTransferServer(root, 0, null, null);
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getPort();
            HttpResult zipRes = request("POST", base + "/api/download-zip", "application/json",
                    "{\"paths\":[\"a/foo.txt\",\"b/foo.txt\",\"b\"]}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals(200, zipRes.status, "ZIP with overlapping paths must return 200");
            Map<String, byte[]> entries = readZipEntries(zipRes.body);
            assertEquals("from-a", new String(entries.get("foo.txt"), StandardCharsets.UTF_8),
                    "a/foo.txt should be present as foo.txt");
            assertEquals("from-b", new String(entries.get("b/foo.txt"), StandardCharsets.UTF_8),
                    "b/foo.txt should be present once without duplicate ZipException");
            assertEquals("bar-in-b", new String(entries.get("b/bar.txt"), StandardCharsets.UTF_8),
                    "b/bar.txt inside b/ must also be included");
        } finally {
            server.stop();
            deleteTree(tempRoot.toFile());
        }
        pass("testZipDuplicateEntryAndChunkedCloseNoTerminator");
    }

    private static String sendRawHttp(String host, int port, String rawRequest) throws IOException {
        try (Socket socket = new Socket(host, port)) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(rawRequest.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            byte[] resp = readAll(socket.getInputStream());
            return new String(resp, StandardCharsets.ISO_8859_1);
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
        return requestWithChunkSize(method, urlStr, contentType, body, extraHeaders, 0);
    }

    private static HttpResult requestWithChunkSize(
            String method, String urlStr, String contentType, byte[] body, Map<String, String> extraHeaders,
            int chunkSize)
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
            if (chunkSize > 0) {
                conn.setChunkedStreamingMode(chunkSize);
            } else {
                conn.setFixedLengthStreamingMode(body.length);
            }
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
