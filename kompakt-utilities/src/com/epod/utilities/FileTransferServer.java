package com.epod.utilities;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Pure Java 11 embedded HTTP/1.1 file transfer and text-drop server.
 * Zero Android or third-party dependencies.
 */
public final class FileTransferServer {

    public interface Callback {
        void onActivity();
        void onTextDropReceived(String text);
        String getSharedText();
    }

    public interface ThumbnailProvider {
        ThumbnailResult getThumbnail(File file, int maxDimPx);
    }

    public static final class ThumbnailResult {
        public final byte[] bytes;
        public final String contentType;

        public ThumbnailResult(byte[] bytes, String contentType) {
            this.bytes = bytes;
            this.contentType = contentType;
        }
    }

    private static final int WORKER_THREADS = 8;
    private static final int MAX_QUEUED_CONNECTIONS = 32;
    private static final int SOCKET_TIMEOUT_MS = 30_000;
    private static final int DEFAULT_HEADER_TIMEOUT_MS = 10_000;
    private static final int MAX_TEXT_BODY_BYTES = 64 * 1024;
    private static final int MAX_SMALL_BODY_BYTES = 8 * 1024;
    private static final String UPLOAD_TEMP_PREFIX = ".epod_upload_";
    private static final String UPLOAD_TEMP_SUFFIX = ".part";

    private final String rootCanonical;
    private final int requestedPort;
    private final Callback callback;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Object renameLock = new Object();
    private final HttpSecurityGuards securityGuards;
    private final PinSessionAuth pinAuth;

    private volatile String sharedText = "";
    private volatile boolean running = false;
    private volatile int boundPort = -1;
    private volatile int headerTimeoutMs = DEFAULT_HEADER_TIMEOUT_MS;
    private volatile ThumbnailProvider thumbnailProvider;
    private final AtomicInteger activeRequests = new AtomicInteger(0);
    private final Set<Socket> activeSockets = Collections.newSetFromMap(new ConcurrentHashMap<>());

    private ServerSocket serverSocket;
    private ExecutorService executor;
    private Thread acceptThread;

    public FileTransferServer(File rootDir, int port, String pinOrNull, Callback callback) {
        if (rootDir == null) {
            throw new IllegalArgumentException("rootDir must not be null");
        }
        try {
            this.rootCanonical = rootDir.getCanonicalPath();
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to canonicalize rootDir: " + rootDir, e);
        }
        File canonicalRoot = new File(this.rootCanonical);
        String rootPrefix = this.rootCanonical.endsWith(File.separator)
                ? this.rootCanonical
                : this.rootCanonical + File.separator;
        this.securityGuards = new HttpSecurityGuards(canonicalRoot, this.rootCanonical, rootPrefix);
        this.requestedPort = port;
        this.pinAuth = new PinSessionAuth(pinOrNull, this.secureRandom);
        this.callback = callback;
    }

    /**
     * Tries to bind and start a FileTransferServer on the first available port in [startPort, endPort].
     */
    public static FileTransferServer startOnAvailablePort(
            File rootDir, int startPort, int endPort, String pinOrNull, Callback callback) throws IOException {
        IOException lastError = null;
        for (int p = startPort; p <= endPort; p++) {
            FileTransferServer server = new FileTransferServer(rootDir, p, pinOrNull, callback);
            try {
                server.start();
                return server;
            } catch (IOException e) {
                lastError = e;
            }
        }
        throw lastError != null ? lastError : new IOException("No available port in range " + startPort + ".." + endPort);
    }

    public synchronized void start() throws IOException {
        if (running) {
            return;
        }
        ServerSocket ss = new ServerSocket();
        try {
            ss.setReuseAddress(true);
            ss.bind(new java.net.InetSocketAddress(InetAddress.getByName("0.0.0.0"), requestedPort), 32);
        } catch (IOException e) {
            HttpCodecAndJson.closeQuietly(ss);
            throw e;
        }
        this.serverSocket = ss;
        this.boundPort = ss.getLocalPort();
        this.running = true;

        final AtomicInteger threadCounter = new AtomicInteger(1);
        this.executor = new ThreadPoolExecutor(
                WORKER_THREADS,
                WORKER_THREADS,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(MAX_QUEUED_CONNECTIONS),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "epod-ft-worker-" + threadCounter.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                });

        this.acceptThread = new Thread(this::acceptLoop, "epod-ft-accept");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        for (Socket s : activeSockets) {
            HttpCodecAndJson.closeQuietly(s);
        }
        activeSockets.clear();
        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
    }

    public boolean isRunning() {
        return running;
    }

    public int getPort() {
        return boundPort;
    }

    public String getPin() {
        return pinAuth.getPin();
    }

    public int getActiveRequestCount() {
        return activeRequests.get();
    }

    public void setThumbnailProvider(ThumbnailProvider provider) {
        this.thumbnailProvider = provider;
    }

    void setHeaderTimeoutMsForTest(int timeoutMs) {
        this.headerTimeoutMs = Math.max(50, timeoutMs);
    }

    public void setPin(String pinOrNull) {
        pinAuth.setPin(pinOrNull);
    }

    private void acceptLoop() {
        while (running) {
            ServerSocket ss = this.serverSocket;
            if (ss == null || ss.isClosed()) {
                break;
            }
            try {
                final Socket client = ss.accept();
                activeSockets.add(client);
                if (!running) {
                    activeSockets.remove(client);
                    HttpCodecAndJson.closeQuietly(client);
                    break;
                }
                ExecutorService pool = this.executor;
                if (pool == null || pool.isShutdown()) {
                    activeSockets.remove(client);
                    HttpCodecAndJson.closeQuietly(client);
                    break;
                }
                try {
                    pool.execute(() -> handleConnection(client));
                } catch (RejectedExecutionException e) {
                    activeSockets.remove(client);
                    HttpCodecAndJson.closeQuietly(client);
                    if (!running || pool.isShutdown()) {
                        break;
                    }
                }
            } catch (SocketException e) {
                if (!running) {
                    break;
                }
            } catch (IOException e) {
                if (!running) {
                    break;
                }
            }
        }
    }

    private void handleConnection(Socket socket) {
        boolean countedActive = false;
        activeSockets.add(socket);
        try {
            if (!running) {
                return;
            }
            int hdrTimeout = this.headerTimeoutMs;
            socket.setSoTimeout(hdrTimeout);
            BufferedInputStream in = new BufferedInputStream(
                    socket.getInputStream(), HttpCodecAndJson.STREAM_BUFFER_SIZE);
            OutputStream out = socket.getOutputStream();

            HttpCodecAndJson.HttpRequest req;
            try {
                req = HttpCodecAndJson.readRequestHead(socket, in, hdrTimeout);
            } catch (HttpCodecAndJson.HttpStatusException e) {
                HttpCodecAndJson.sendJsonError(out, e.status, e.reason, e.getMessage(), false);
                return;
            }
            if (req == null || !running) {
                return;
            }

            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            activeRequests.incrementAndGet();
            countedActive = true;
            notifyActivity();

            String clientIp = socket.getInetAddress() != null
                    ? socket.getInetAddress().getHostAddress()
                    : "unknown";

            routeRequest(req, in, out, clientIp);
        } catch (SocketTimeoutException ignored) {
        } catch (IOException ignored) {
        } finally {
            activeSockets.remove(socket);
            if (countedActive) {
                activeRequests.decrementAndGet();
                notifyActivity();
            }
            HttpCodecAndJson.closeQuietly(socket);
        }
    }

    private void notifyActivity() {
        if (callback != null) {
            try {
                callback.onActivity();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void routeRequest(
            HttpCodecAndJson.HttpRequest req,
            BufferedInputStream in,
            OutputStream out,
            String clientIp) throws IOException {
        String method = req.method;
        String path = req.path;

        String rawHost = req.headers.get("host");
        if (rawHost != null && !HttpSecurityGuards.isAllowedHostHeader(rawHost, this.boundPort)) {
            HttpCodecAndJson.sendJsonError(
                    out, 403, "Forbidden", "Forbidden Host header", path.startsWith("/api/"));
            return;
        }
        if ("POST".equals(method) && !HttpSecurityGuards.isAllowedPostOrigin(req, rawHost, this.boundPort)) {
            HttpCodecAndJson.sendJsonError(
                    out, 403, "Forbidden", "Cross-site POST forbidden", path.startsWith("/api/"));
            return;
        }

        if ("GET".equals(method) && "/".equals(path)) {
            boolean locked = pinAuth.isPinEnabled();
            boolean authed = !locked || pinAuth.isAuthenticated(req);
            byte[] html = FileTransferWebSpa.buildSpaHtml(locked, authed).getBytes(StandardCharsets.UTF_8);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Content-Type", "text/html; charset=utf-8");
            headers.put("Cache-Control", "no-store");
            HttpCodecAndJson.sendResponse(out, 200, "OK", headers, html);
            return;
        }

        if ("POST".equals(method) && "/api/auth".equals(path)) {
            pinAuth.handleAuth(req, in, out, clientIp, MAX_SMALL_BODY_BYTES);
            return;
        }

        if (path.startsWith("/api/")) {
            if (pinAuth.isPinEnabled() && !pinAuth.isAuthenticated(req)) {
                HttpCodecAndJson.sendJsonError(out, 401, "Unauthorized", "Authentication required", true);
                return;
            }
            try {
                if ("GET".equals(method) && "/api/list".equals(path)) {
                    handleList(req, out);
                } else if ("GET".equals(method) && "/api/download".equals(path)) {
                    handleDownload(req, out);
                } else if ("GET".equals(method) && "/api/thumb".equals(path)) {
                    handleThumb(req, out);
                } else if ("POST".equals(method) && "/api/download-zip".equals(path)) {
                    handleDownloadZip(req, in, out);
                } else if ("POST".equals(method) && "/api/upload".equals(path)) {
                    handleUpload(req, in, out);
                } else if ("POST".equals(method) && "/api/mkdir".equals(path)) {
                    handleMkdir(req, in, out);
                } else if ("POST".equals(method) && "/api/delete".equals(path)) {
                    handleDelete(req, in, out);
                } else if ("GET".equals(method) && "/api/text".equals(path)) {
                    handleGetText(out);
                } else if ("POST".equals(method) && "/api/text".equals(path)) {
                    handlePostText(req, in, out);
                } else {
                    HttpCodecAndJson.sendJsonError(out, 404, "Not Found", "Unknown endpoint", true);
                }
            } catch (HttpCodecAndJson.HttpStatusException e) {
                HttpCodecAndJson.sendJsonError(out, e.status, e.reason, e.getMessage(), true);
            }
            return;
        }

        HttpCodecAndJson.sendJsonError(out, 404, "Not Found", "Not found", false);
    }

    // ==================== API Handlers ====================

    private void handleList(HttpCodecAndJson.HttpRequest req, OutputStream out)
            throws IOException, HttpCodecAndJson.HttpStatusException {
        String rawPath = req.queryParams.get("path");
        File dir = securityGuards.resolveSafePath(rawPath, false);
        if (!dir.exists() || !dir.isDirectory()) {
            throw new HttpCodecAndJson.HttpStatusException(404, "Not Found", "Directory not found");
        }

        String relPath = securityGuards.toRelativePath(dir);
        String parentPath = HttpSecurityGuards.computeParentPath(relPath);
        String defaultPath = "";

        File[] children = dir.listFiles();
        List<File> list = new ArrayList<>();
        if (children != null) {
            for (File f : children) {
                String n = f.getName();
                if (n.startsWith(UPLOAD_TEMP_PREFIX) && n.endsWith(UPLOAD_TEMP_SUFFIX)) {
                    continue;
                }
                list.add(f);
            }
        }

        Collections.sort(list, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                boolean da = a.isDirectory();
                boolean db = b.isDirectory();
                if (da != db) {
                    return da ? -1 : 1;
                }
                int ci = a.getName().compareToIgnoreCase(b.getName());
                if (ci != 0) {
                    return ci;
                }
                return a.getName().compareTo(b.getName());
            }
        });

        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"path\":").append(HttpCodecAndJson.jsonString(relPath))
          .append(",\"parent\":").append(HttpCodecAndJson.jsonString(parentPath))
          .append(",\"defaultPath\":").append(HttpCodecAndJson.jsonString(defaultPath))
          .append(",\"entries\":[");
        for (int i = 0; i < list.size(); i++) {
            File f = list.get(i);
            if (i > 0) {
                sb.append(',');
            }
            boolean isDir = f.isDirectory();
            sb.append("{\"name\":").append(HttpCodecAndJson.jsonString(f.getName()))
              .append(",\"dir\":").append(isDir)
              .append(",\"size\":").append(isDir ? 0L : f.length())
              .append(",\"mtime\":").append(f.lastModified())
              .append('}');
        }
        sb.append("]}");

        HttpCodecAndJson.sendJsonOk(out, sb.toString(), null);
    }

    private void handleDownload(HttpCodecAndJson.HttpRequest req, OutputStream out)
            throws IOException, HttpCodecAndJson.HttpStatusException {
        String rawPath = req.queryParams.get("path");
        if (rawPath == null || rawPath.isEmpty()) {
            throw new HttpCodecAndJson.HttpStatusException(400, "Bad Request", "Missing path parameter");
        }
        File file = securityGuards.resolveSafePath(rawPath, false);
        if (!file.exists() || !file.isFile()) {
            throw new HttpCodecAndJson.HttpStatusException(404, "Not Found", "File not found");
        }

        long totalLen = file.length();
        String rangeHeader = req.headers.get("range");
        long start = 0;
        long end = totalLen - 1;
        boolean partial = false;

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            String spec = rangeHeader.substring("bytes=".length()).trim();
            int comma = spec.indexOf(',');
            if (comma >= 0) {
                spec = spec.substring(0, comma).trim();
            }
            int dash = spec.indexOf('-');
            if (dash < 0) {
                sendRangeNotSatisfiable(out, totalLen);
                return;
            }
            String startStr = spec.substring(0, dash).trim();
            String endStr = spec.substring(dash + 1).trim();
            try {
                if (startStr.isEmpty()) {
                    long suffix = Long.parseLong(endStr);
                    if (suffix <= 0 || totalLen == 0) {
                        sendRangeNotSatisfiable(out, totalLen);
                        return;
                    }
                    start = Math.max(0, totalLen - suffix);
                    end = totalLen - 1;
                } else {
                    start = Long.parseLong(startStr);
                    end = endStr.isEmpty() ? (totalLen - 1) : Long.parseLong(endStr);
                    if (end >= totalLen) {
                        end = totalLen - 1;
                    }
                }
            } catch (NumberFormatException e) {
                sendRangeNotSatisfiable(out, totalLen);
                return;
            }
            if (start < 0 || start > end || start >= totalLen) {
                sendRangeNotSatisfiable(out, totalLen);
                return;
            }
            partial = true;
        }

        long contentLen = (totalLen == 0) ? 0 : (end - start + 1);
        String contentType = HttpCodecAndJson.guessContentType(file.getName());
        boolean inline = "1".equals(req.queryParams.get("inline"))
                && HttpCodecAndJson.isSafeInlineMediaType(contentType);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", contentType);
        headers.put("Content-Disposition",
                inline ? "inline" : HttpCodecAndJson.buildContentDisposition(file.getName()));
        headers.put("Accept-Ranges", "bytes");
        headers.put("Cache-Control", "no-store");
        headers.put("Content-Length", String.valueOf(contentLen));
        if (partial) {
            headers.put("Content-Range", "bytes " + start + "-" + end + "/" + totalLen);
            HttpCodecAndJson.writeResponseHead(out, 206, "Partial Content", headers);
        } else {
            HttpCodecAndJson.writeResponseHead(out, 200, "OK", headers);
        }

        if (contentLen > 0) {
            byte[] buf = new byte[HttpCodecAndJson.STREAM_BUFFER_SIZE];
            try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                raf.seek(start);
                long remaining = contentLen;
                while (remaining > 0) {
                    int toRead = (int) Math.min(buf.length, remaining);
                    int n = raf.read(buf, 0, toRead);
                    if (n < 0) {
                        break;
                    }
                    out.write(buf, 0, n);
                    remaining -= n;
                }
            }
        }
        out.flush();
    }

    private void sendRangeNotSatisfiable(OutputStream out, long totalLen) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Range", "bytes */" + totalLen);
        headers.put("Cache-Control", "no-store");
        HttpCodecAndJson.sendResponse(out, 416, "Range Not Satisfiable", headers, new byte[0]);
    }

    private void handleThumb(HttpCodecAndJson.HttpRequest req, OutputStream out)
            throws IOException, HttpCodecAndJson.HttpStatusException {
        String rawPath = req.queryParams.get("path");
        if (rawPath == null || rawPath.isEmpty()) {
            throw new HttpCodecAndJson.HttpStatusException(400, "Bad Request", "Missing path parameter");
        }
        File file = securityGuards.resolveSafePath(rawPath, false);
        if (!file.exists() || !file.isFile()) {
            throw new HttpCodecAndJson.HttpStatusException(404, "Not Found", "File not found");
        }

        int maxDim = 128;
        String rawSize = req.queryParams.get("s");
        if (rawSize != null && !rawSize.isEmpty()) {
            try {
                maxDim = Integer.parseInt(rawSize.trim());
            } catch (NumberFormatException ignored) {
                maxDim = 128;
            }
            if (maxDim < 32) {
                maxDim = 32;
            } else if (maxDim > 320) {
                maxDim = 320;
            }
        }

        ThumbnailProvider provider = this.thumbnailProvider;
        if (provider == null || !HttpCodecAndJson.isThumbnailCandidate(file.getName())) {
            throw new HttpCodecAndJson.HttpStatusException(404, "Not Found", "Thumbnail unavailable");
        }

        String etag = "\"" + file.length() + "-" + file.lastModified() + "-" + maxDim + "\"";
        String ifNoneMatch = req.headers.get("if-none-match");
        if (matchesETag(ifNoneMatch, etag)) {
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("ETag", etag);
            headers.put("Cache-Control", "private, max-age=300");
            HttpCodecAndJson.writeResponseHead(out, 304, "Not Modified", headers);
            out.flush();
            return;
        }

        ThumbnailResult result = provider.getThumbnail(file, maxDim);
        if (result == null || result.bytes == null || result.bytes.length == 0) {
            throw new HttpCodecAndJson.HttpStatusException(404, "Not Found", "Thumbnail unavailable");
        }

        String contentType = (result.contentType != null && !result.contentType.isEmpty())
                ? result.contentType
                : "image/jpeg";
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", contentType);
        headers.put("Content-Disposition", "inline");
        headers.put("ETag", etag);
        headers.put("Cache-Control", "private, max-age=300");
        HttpCodecAndJson.sendResponse(out, 200, "OK", headers, result.bytes);
    }

    private static boolean matchesETag(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || ifNoneMatch.isEmpty()) {
            return false;
        }
        String trimmed = ifNoneMatch.trim();
        if (trimmed.equals(etag) || trimmed.contains(etag)) {
            return true;
        }
        String[] tokens = trimmed.split(",");
        for (String token : tokens) {
            String t = token.trim();
            if (t.startsWith("W/")) {
                t = t.substring(2).trim();
            }
            if (t.equals(etag)) {
                return true;
            }
        }
        return false;
    }

    private void handleDownloadZip(HttpCodecAndJson.HttpRequest req, BufferedInputStream in, OutputStream out)
            throws IOException, HttpCodecAndJson.HttpStatusException {
        byte[] body = HttpCodecAndJson.readBoundedBody(req, in, MAX_TEXT_BODY_BYTES);
        List<String> requestedPaths = HttpCodecAndJson.parsePathsFromBody(req.headers.get("content-type"), body);
        if (requestedPaths.isEmpty()) {
            throw new HttpCodecAndJson.HttpStatusException(400, "Bad Request", "Missing paths parameter");
        }

        List<File> targets = new ArrayList<>();
        Set<String> seenTargets = new LinkedHashSet<>();
        for (String rawPath : requestedPaths) {
            File target = securityGuards.resolveSafePath(rawPath, true, false);
            if (!target.exists()) {
                throw new HttpCodecAndJson.HttpStatusException(404, "Not Found", "Path not found");
            }
            String canon = target.getCanonicalPath();
            if (seenTargets.add(canon)) {
                targets.add(target);
            }
        }

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/zip");
        headers.put("Content-Disposition", "attachment; filename=\"kompakt-files.zip\"");
        headers.put("Cache-Control", "no-store");
        headers.put("Transfer-Encoding", "chunked");
        HttpCodecAndJson.writeResponseHead(out, 200, "OK", headers);

        ChunkedOutputStream chunkedOut = new ChunkedOutputStream(out);
        Set<String> usedTopNames = new HashSet<>();
        Set<String> activeDirCanons = new HashSet<>();
        Set<String> writtenEntryPaths = new HashSet<>();
        byte[] buf = new byte[HttpCodecAndJson.STREAM_BUFFER_SIZE];
        BufferedOutputStream bufferedOut = new BufferedOutputStream(
                chunkedOut, HttpCodecAndJson.STREAM_BUFFER_SIZE);
        ZipOutputStream zos = new ZipOutputStream(bufferedOut);
        try {
            for (File target : targets) {
                String entryName = target.getName();
                if (!usedTopNames.add(entryName)) {
                    String rel = securityGuards.toRelativePath(target);
                    entryName = (!rel.isEmpty() && usedTopNames.add(rel))
                            ? rel
                            : pickUniqueZipName(entryName, usedTopNames);
                }
                addToZip(zos, target, entryName, activeDirCanons, writtenEntryPaths, buf);
            }
            zos.finish();
            zos.flush();
            bufferedOut.flush();
            chunkedOut.finish();
        } finally {
            try {
                zos.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static String pickUniqueZipName(String baseName, Set<String> usedNames) {
        int dot = baseName.lastIndexOf('.');
        String base = (dot > 0) ? baseName.substring(0, dot) : baseName;
        String ext = (dot > 0) ? baseName.substring(dot) : "";
        for (int i = 1; i < 10_000; i++) {
            String candidate = base + " (" + i + ")" + ext;
            if (usedNames.add(candidate)) {
                return candidate;
            }
        }
        String fallback = base + "_" + System.currentTimeMillis() + ext;
        usedNames.add(fallback);
        return fallback;
    }

    private void addToZip(
            ZipOutputStream zos,
            File file,
            String entryPath,
            Set<String> activeDirCanons,
            Set<String> writtenEntryPaths,
            byte[] buf)
            throws IOException {
        if (!file.exists()) {
            return;
        }
        String canon = file.getCanonicalPath();
        if (!securityGuards.isInsideRootCanonical(canon)) {
            return;
        }
        String name = file.getName();
        if (name.startsWith(UPLOAD_TEMP_PREFIX) && name.endsWith(UPLOAD_TEMP_SUFFIX)) {
            return;
        }
        if (file.isDirectory()) {
            if (!activeDirCanons.add(canon)) {
                return;
            }
            try {
                String dirEntryName = entryPath + "/";
                if (writtenEntryPaths.add(dirEntryName)) {
                    ZipEntry dirEntry = new ZipEntry(dirEntryName);
                    long mtime = file.lastModified();
                    if (mtime > 0) {
                        dirEntry.setTime(mtime);
                    }
                    zos.putNextEntry(dirEntry);
                    zos.closeEntry();
                }

                File[] children = file.listFiles();
                if (children != null) {
                    Arrays.sort(children, Comparator.comparing(File::getName));
                    for (File child : children) {
                        addToZip(zos, child, entryPath + "/" + child.getName(), activeDirCanons, writtenEntryPaths, buf);
                    }
                }
            } finally {
                activeDirCanons.remove(canon);
            }
        } else if (file.isFile()) {
            if (!writtenEntryPaths.add(entryPath)) {
                return;
            }
            ZipEntry fileEntry = new ZipEntry(entryPath);
            long mtime = file.lastModified();
            if (mtime > 0) {
                fileEntry.setTime(mtime);
            }
            zos.putNextEntry(fileEntry);
            try (FileInputStream fis = new FileInputStream(file)) {
                int n;
                while ((n = fis.read(buf)) != -1) {
                    zos.write(buf, 0, n);
                }
            }
            zos.closeEntry();
        }
    }

    private void handleUpload(HttpCodecAndJson.HttpRequest req, BufferedInputStream in, OutputStream out)
            throws IOException, HttpCodecAndJson.HttpStatusException {
        String rawDir = req.queryParams.get("path");
        String rawName = req.queryParams.get("name");
        String safeName = HttpSecurityGuards.sanitizeFilename(rawName);
        File targetDir = securityGuards.resolveSafePath(rawDir, false);
        if (!targetDir.exists() || !targetDir.isDirectory()) {
            throw new HttpCodecAndJson.HttpStatusException(404, "Not Found", "Target directory not found");
        }

        boolean chunked = HttpCodecAndJson.isChunkedTransfer(req.headers.get("transfer-encoding"));
        long contentLength = -1;
        if (!chunked) {
            String clHeader = req.headers.get("content-length");
            if (clHeader == null) {
                throw new HttpCodecAndJson.HttpStatusException(411, "Length Required", "Content-Length required");
            }
            try {
                contentLength = Long.parseLong(clHeader.trim());
                if (contentLength < 0) {
                    throw new HttpCodecAndJson.HttpStatusException(400, "Bad Request", "Invalid Content-Length");
                }
            } catch (NumberFormatException e) {
                throw new HttpCodecAndJson.HttpStatusException(400, "Bad Request", "Invalid Content-Length");
            }
        }

        String randHex = Long.toHexString(secureRandom.nextLong());
        File tempFile = new File(targetDir, UPLOAD_TEMP_PREFIX + randHex + UPLOAD_TEMP_SUFFIX);
        securityGuards.verifyInsideRoot(tempFile);

        long written = 0;
        boolean moved = false;
        try {
            try (FileOutputStream fos = new FileOutputStream(tempFile)) {
                if (chunked) {
                    written = HttpCodecAndJson.streamChunkedTo(in, fos, -1);
                } else {
                    written = HttpCodecAndJson.streamFixedTo(in, fos, contentLength);
                }
                fos.flush();
            }

            File finalFile;
            synchronized (renameLock) {
                finalFile = HttpSecurityGuards.pickNonCollidingFile(targetDir, safeName);
                securityGuards.verifyInsideRoot(finalFile);
                try {
                    Files.move(tempFile.toPath(), finalFile.toPath(), StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicFallback) {
                    if (!tempFile.renameTo(finalFile)) {
                        Files.move(tempFile.toPath(), finalFile.toPath());
                    }
                }
                moved = true;
            }

            String json = "{\"ok\":true,\"name\":" + HttpCodecAndJson.jsonString(finalFile.getName())
                    + ",\"size\":" + written + "}";
            HttpCodecAndJson.sendJsonOk(out, json, null);
        } finally {
            if (!moved && tempFile.exists()) {
                tempFile.delete();
            }
        }
    }

    private void handleMkdir(HttpCodecAndJson.HttpRequest req, BufferedInputStream in, OutputStream out)
            throws IOException, HttpCodecAndJson.HttpStatusException {
        byte[] body = HttpCodecAndJson.readBoundedBody(req, in, MAX_SMALL_BODY_BYTES);
        Map<String, String> params;
        try {
            params = HttpCodecAndJson.parseJsonOrForm(req.headers.get("content-type"), body);
        } catch (HttpCodecAndJson.HttpStatusException e) {
            HttpCodecAndJson.sendJsonError(out, e.status, e.reason, e.getMessage(), true);
            return;
        }
        String rawDir = params.get("path");
        String rawName = params.get("name");
        String safeName = HttpSecurityGuards.sanitizeFilename(rawName);
        File parentDir = securityGuards.resolveSafePath(rawDir, false);
        if (!parentDir.exists() || !parentDir.isDirectory()) {
            throw new HttpCodecAndJson.HttpStatusException(404, "Not Found", "Parent directory not found");
        }
        File newDir = new File(parentDir, safeName);
        securityGuards.verifyInsideRoot(newDir);
        if (newDir.exists()) {
            throw new HttpCodecAndJson.HttpStatusException(409, "Conflict", "Already exists");
        }
        if (!newDir.mkdir()) {
            throw new HttpCodecAndJson.HttpStatusException(
                    500, "Internal Server Error", "Failed to create directory");
        }
        HttpCodecAndJson.sendJsonOk(out, "{\"ok\":true}", null);
    }

    private void handleDelete(HttpCodecAndJson.HttpRequest req, BufferedInputStream in, OutputStream out)
            throws IOException, HttpCodecAndJson.HttpStatusException {
        byte[] body = HttpCodecAndJson.readBoundedBody(req, in, MAX_SMALL_BODY_BYTES);
        Map<String, String> params;
        try {
            params = HttpCodecAndJson.parseJsonOrForm(req.headers.get("content-type"), body);
        } catch (HttpCodecAndJson.HttpStatusException e) {
            HttpCodecAndJson.sendJsonError(out, e.status, e.reason, e.getMessage(), true);
            return;
        }
        String rawPath = params.get("path");
        if (rawPath == null || rawPath.trim().isEmpty()) {
            throw new HttpCodecAndJson.HttpStatusException(403, "Forbidden", "Cannot delete root directory");
        }
        File target = securityGuards.resolveSafePath(rawPath, true, true);
        if (!Files.isSymbolicLink(target.toPath()) && target.getCanonicalPath().equals(rootCanonical)) {
            throw new HttpCodecAndJson.HttpStatusException(403, "Forbidden", "Cannot delete root directory");
        }
        if (!target.exists() && !Files.isSymbolicLink(target.toPath())) {
            throw new HttpCodecAndJson.HttpStatusException(404, "Not Found", "Path not found");
        }
        deleteRecursively(target);
        HttpCodecAndJson.sendJsonOk(out, "{\"ok\":true}", null);
    }

    private void deleteRecursively(File file) throws IOException, HttpCodecAndJson.HttpStatusException {
        if (Files.isSymbolicLink(file.toPath())) {
            if (!file.delete()) {
                throw new IOException("Failed to delete symlink: " + file.getName());
            }
            return;
        }
        securityGuards.verifyInsideRoot(file);
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        if (!file.delete()) {
            throw new IOException("Failed to delete: " + file.getName());
        }
    }

    private void handleGetText(OutputStream out) throws IOException {
        String text = null;
        if (callback != null) {
            try {
                text = callback.getSharedText();
            } catch (RuntimeException ignored) {
            }
        }
        if (text == null) {
            text = this.sharedText;
        }
        if (text == null) {
            text = "";
        }
        HttpCodecAndJson.sendJsonOk(out, "{\"text\":" + HttpCodecAndJson.jsonString(text) + "}", null);
    }

    private void handlePostText(HttpCodecAndJson.HttpRequest req, BufferedInputStream in, OutputStream out)
            throws IOException, HttpCodecAndJson.HttpStatusException {
        byte[] body = HttpCodecAndJson.readBoundedBody(req, in, MAX_TEXT_BODY_BYTES);
        String contentType = req.headers.get("content-type");
        String text;
        if (contentType != null && contentType.toLowerCase(Locale.US).startsWith("text/plain")) {
            text = new String(body, StandardCharsets.UTF_8);
        } else {
            Map<String, String> params = HttpCodecAndJson.parseJsonOrForm(contentType, body);
            if (params.containsKey("text")) {
                text = params.get("text");
            } else {
                text = new String(body, StandardCharsets.UTF_8);
            }
        }
        if (text == null) {
            text = "";
        }
        if (text.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_BODY_BYTES) {
            throw new HttpCodecAndJson.HttpStatusException(413, "Payload Too Large", "Text exceeds 64 KB limit");
        }
        if (!running) {
            throw new HttpCodecAndJson.HttpStatusException(503, "Service Unavailable", "Server stopping");
        }
        this.sharedText = text;
        if (callback != null) {
            try {
                callback.onTextDropReceived(text);
            } catch (RuntimeException ignored) {
            }
        }
        HttpCodecAndJson.sendJsonOk(out, "{\"ok\":true}", null);
    }

    static String jsonString(String s) {
        return HttpCodecAndJson.jsonString(s);
    }

    static String getMediaKind(String name) {
        return HttpCodecAndJson.getMediaKind(name);
    }

    static final class ChunkedOutputStream extends HttpCodecAndJson.ChunkedOutputStream {
        ChunkedOutputStream(OutputStream out) {
            super(out);
        }
    }
}
