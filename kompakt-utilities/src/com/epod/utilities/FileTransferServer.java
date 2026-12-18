package com.epod.utilities;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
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
    private static final int STREAM_BUFFER_SIZE = 64 * 1024;
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final int MAX_TEXT_BODY_BYTES = 64 * 1024;
    private static final int MAX_SMALL_BODY_BYTES = 8 * 1024;
    private static final int MAX_FAILED_AUTH_ATTEMPTS = 5;
    private static final long AUTH_WINDOW_MS = 60_000L;
    private static final int MAX_TRACKED_IPS = 256;
    private static final int MAX_SESSIONS = 64;
    private static final String SESSION_COOKIE_NAME = "epod_ft_session";
    private static final String UPLOAD_TEMP_PREFIX = ".epod_upload_";
    private static final String UPLOAD_TEMP_SUFFIX = ".part";

    private final File rootDir;
    private final String rootCanonical;
    private final String rootPrefix;
    private final int requestedPort;
    private final Callback callback;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Object renameLock = new Object();

    // Active session tokens (guarded by sessions)
    private final LinkedHashSet<String> sessions = new LinkedHashSet<>();

    // Per-IP failed auth timestamps (guarded by authFailures)
    private final LinkedHashMap<String, List<Long>> authFailures = new LinkedHashMap<>();

    private volatile String pin;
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
        this.rootDir = new File(this.rootCanonical);
        this.rootPrefix = this.rootCanonical.endsWith(File.separator)
                ? this.rootCanonical
                : this.rootCanonical + File.separator;
        this.requestedPort = port;
        this.pin = normalizePin(pinOrNull);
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
            closeQuietly(ss);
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
            closeQuietly(s);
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
        return pin;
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
        String normalized = normalizePin(pinOrNull);
        this.pin = normalized;
        synchronized (sessions) {
            sessions.clear();
        }
        synchronized (authFailures) {
            authFailures.clear();
        }
    }

    private static String normalizePin(String pinOrNull) {
        if (pinOrNull == null) {
            return null;
        }
        String trimmed = pinOrNull.trim();
        return trimmed.isEmpty() ? null : trimmed;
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
                    closeQuietly(client);
                    break;
                }
                ExecutorService pool = this.executor;
                if (pool == null || pool.isShutdown()) {
                    activeSockets.remove(client);
                    closeQuietly(client);
                    break;
                }
                try {
                    pool.execute(() -> handleConnection(client));
                } catch (RejectedExecutionException e) {
                    activeSockets.remove(client);
                    closeQuietly(client);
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
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), STREAM_BUFFER_SIZE);
            OutputStream out = socket.getOutputStream();

            HttpRequest req;
            try {
                req = readRequestHead(socket, in, hdrTimeout);
            } catch (HttpStatusException e) {
                sendJsonError(out, e.status, e.reason, e.getMessage(), false);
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
            closeQuietly(socket);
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

    private void routeRequest(HttpRequest req, BufferedInputStream in, OutputStream out, String clientIp)
            throws IOException {
        String method = req.method;
        String path = req.path;

        String rawHost = req.headers.get("host");
        if (rawHost != null && !isAllowedHostHeader(rawHost, this.boundPort)) {
            sendJsonError(out, 403, "Forbidden", "Forbidden Host header", path.startsWith("/api/"));
            return;
        }
        if ("POST".equals(method) && !isAllowedPostOrigin(req, rawHost, this.boundPort)) {
            sendJsonError(out, 403, "Forbidden", "Cross-site POST forbidden", path.startsWith("/api/"));
            return;
        }

        if ("GET".equals(method) && "/".equals(path)) {
            boolean locked = isPinEnabled();
            boolean authed = !locked || isAuthenticated(req);
            byte[] html = buildSpaHtml(locked, authed).getBytes(StandardCharsets.UTF_8);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Content-Type", "text/html; charset=utf-8");
            headers.put("Cache-Control", "no-store");
            sendResponse(out, 200, "OK", headers, html);
            return;
        }

        if ("POST".equals(method) && "/api/auth".equals(path)) {
            handleAuth(req, in, out, clientIp);
            return;
        }

        if (path.startsWith("/api/")) {
            if (isPinEnabled() && !isAuthenticated(req)) {
                sendJsonError(out, 401, "Unauthorized", "Authentication required", true);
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
                    sendJsonError(out, 404, "Not Found", "Unknown endpoint", true);
                }
            } catch (HttpStatusException e) {
                sendJsonError(out, e.status, e.reason, e.getMessage(), true);
            }
            return;
        }

        sendJsonError(out, 404, "Not Found", "Not found", false);
    }

    // ==================== Auth & Rate Limiting ====================

    private boolean isPinEnabled() {
        String currentPin = this.pin;
        return currentPin != null && !currentPin.isEmpty();
    }

    private boolean isAuthenticated(HttpRequest req) {
        String cookieHeader = req.headers.get("cookie");
        if (cookieHeader == null || cookieHeader.isEmpty()) {
            return false;
        }
        String token = extractCookie(cookieHeader, SESSION_COOKIE_NAME);
        if (token == null || token.isEmpty()) {
            return false;
        }
        byte[] candidateBytes = token.getBytes(StandardCharsets.UTF_8);
        synchronized (sessions) {
            boolean matched = false;
            for (String active : sessions) {
                if (MessageDigest.isEqual(candidateBytes, active.getBytes(StandardCharsets.UTF_8))) {
                    matched = true;
                }
            }
            return matched;
        }
    }

    private void handleAuth(HttpRequest req, BufferedInputStream in, OutputStream out, String clientIp)
            throws IOException {
        byte[] body;
        try {
            body = readBoundedBody(req, in, MAX_SMALL_BODY_BYTES);
        } catch (HttpStatusException e) {
            sendJsonError(out, e.status, e.reason, e.getMessage(), true);
            return;
        }

        String currentPin = this.pin;
        if (currentPin == null || currentPin.isEmpty()) {
            sendJsonOk(out, "{\"ok\":true}", null);
            return;
        }

        Map<String, String> params;
        try {
            params = parseJsonOrForm(req.headers.get("content-type"), body);
        } catch (HttpStatusException e) {
            sendJsonError(out, e.status, e.reason, e.getMessage(), true);
            return;
        }
        String submittedPin = params.get("pin");
        if (submittedPin == null) {
            submittedPin = "";
        }

        long retryAfterSec;
        boolean valid = false;
        synchronized (authFailures) {
            long now = System.currentTimeMillis();
            retryAfterSec = checkAuthRateLimitLocked(clientIp, now);
            if (retryAfterSec == 0) {
                String latestPin = this.pin;
                if (latestPin == null || latestPin.isEmpty()) {
                    sendJsonOk(out, "{\"ok\":true}", null);
                    return;
                }
                valid = MessageDigest.isEqual(
                        submittedPin.getBytes(StandardCharsets.UTF_8),
                        latestPin.getBytes(StandardCharsets.UTF_8));
                if (!valid) {
                    recordAuthFailureLocked(clientIp, now);
                } else {
                    authFailures.remove(clientIp);
                }
            }
        }

        if (retryAfterSec > 0) {
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Content-Type", "application/json; charset=utf-8");
            headers.put("Cache-Control", "no-store");
            headers.put("Retry-After", String.valueOf(retryAfterSec));
            byte[] err = "{\"error\":\"Too many failed attempts\"}".getBytes(StandardCharsets.UTF_8);
            sendResponse(out, 429, "Too Many Requests", headers, err);
            return;
        }

        if (!valid) {
            sendJsonError(out, 403, "Forbidden", "Invalid PIN", true);
            return;
        }

        String token = createSessionToken();
        Map<String, String> extraHeaders = new LinkedHashMap<>();
        extraHeaders.put("Set-Cookie", SESSION_COOKIE_NAME + "=" + token + "; HttpOnly; SameSite=Strict; Path=/");
        sendJsonOk(out, "{\"ok\":true}", extraHeaders);
    }

    private long checkAuthRateLimitLocked(String clientIp, long now) {
        List<Long> times = authFailures.get(clientIp);
        if (times == null || times.isEmpty()) {
            return 0;
        }
        pruneOldTimestamps(times, now);
        if (times.isEmpty()) {
            authFailures.remove(clientIp);
            return 0;
        }
        if (times.size() >= MAX_FAILED_AUTH_ATTEMPTS) {
            long oldest = times.get(0);
            long remainingMs = AUTH_WINDOW_MS - (now - oldest);
            return Math.max(1L, (remainingMs + 999L) / 1000L);
        }
        return 0;
    }

    private void recordAuthFailureLocked(String clientIp, long now) {
        if (!authFailures.containsKey(clientIp) && authFailures.size() >= MAX_TRACKED_IPS) {
            Iterator<String> it = authFailures.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        List<Long> times = authFailures.get(clientIp);
        if (times == null) {
            times = new ArrayList<>();
            authFailures.put(clientIp, times);
        }
        pruneOldTimestamps(times, now);
        times.add(now);
    }

    private static void pruneOldTimestamps(List<Long> times, long now) {
        long cutoff = now - AUTH_WINDOW_MS;
        Iterator<Long> it = times.iterator();
        while (it.hasNext()) {
            if (it.next() < cutoff) {
                it.remove();
            }
        }
    }

    private String createSessionToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        String token = sb.toString();
        synchronized (sessions) {
            if (sessions.size() >= MAX_SESSIONS) {
                Iterator<String> it = sessions.iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            sessions.add(token);
        }
        return token;
    }

    private static String extractCookie(String cookieHeader, String name) {
        String[] parts = cookieHeader.split(";");
        for (String part : parts) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq > 0 && trimmed.substring(0, eq).trim().equals(name)) {
                return trimmed.substring(eq + 1).trim();
            }
        }
        return null;
    }

    // ==================== API Handlers ====================

    private void handleList(HttpRequest req, OutputStream out) throws IOException, HttpStatusException {
        String rawPath = req.queryParams.get("path");
        File dir = resolveSafePath(rawPath, false);
        if (!dir.exists() || !dir.isDirectory()) {
            throw new HttpStatusException(404, "Not Found", "Directory not found");
        }

        String relPath = toRelativePath(dir);
        String parentPath = computeParentPath(relPath);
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
        sb.append("{\"path\":").append(jsonString(relPath))
          .append(",\"parent\":").append(jsonString(parentPath))
          .append(",\"defaultPath\":").append(jsonString(defaultPath))
          .append(",\"entries\":[");
        for (int i = 0; i < list.size(); i++) {
            File f = list.get(i);
            if (i > 0) {
                sb.append(',');
            }
            boolean isDir = f.isDirectory();
            sb.append("{\"name\":").append(jsonString(f.getName()))
              .append(",\"dir\":").append(isDir)
              .append(",\"size\":").append(isDir ? 0L : f.length())
              .append(",\"mtime\":").append(f.lastModified())
              .append('}');
        }
        sb.append("]}");

        sendJsonOk(out, sb.toString(), null);
    }

    private void handleDownload(HttpRequest req, OutputStream out) throws IOException, HttpStatusException {
        String rawPath = req.queryParams.get("path");
        if (rawPath == null || rawPath.isEmpty()) {
            throw new HttpStatusException(400, "Bad Request", "Missing path parameter");
        }
        File file = resolveSafePath(rawPath, false);
        if (!file.exists() || !file.isFile()) {
            throw new HttpStatusException(404, "Not Found", "File not found");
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
        String contentType = guessContentType(file.getName());
        boolean inline = "1".equals(req.queryParams.get("inline")) && isSafeInlineMediaType(contentType);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", contentType);
        headers.put("Content-Disposition", inline ? "inline" : buildContentDisposition(file.getName()));
        headers.put("Accept-Ranges", "bytes");
        headers.put("Cache-Control", "no-store");
        headers.put("Content-Length", String.valueOf(contentLen));
        if (partial) {
            headers.put("Content-Range", "bytes " + start + "-" + end + "/" + totalLen);
            writeResponseHead(out, 206, "Partial Content", headers);
        } else {
            writeResponseHead(out, 200, "OK", headers);
        }

        if (contentLen > 0) {
            byte[] buf = new byte[STREAM_BUFFER_SIZE];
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
        sendResponse(out, 416, "Range Not Satisfiable", headers, new byte[0]);
    }

    private void handleThumb(HttpRequest req, OutputStream out) throws IOException, HttpStatusException {
        String rawPath = req.queryParams.get("path");
        if (rawPath == null || rawPath.isEmpty()) {
            throw new HttpStatusException(400, "Bad Request", "Missing path parameter");
        }
        File file = resolveSafePath(rawPath, false);
        if (!file.exists() || !file.isFile()) {
            throw new HttpStatusException(404, "Not Found", "File not found");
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
        if (provider == null || !isThumbnailCandidate(file.getName())) {
            throw new HttpStatusException(404, "Not Found", "Thumbnail unavailable");
        }

        String etag = "\"" + file.length() + "-" + file.lastModified() + "-" + maxDim + "\"";
        String ifNoneMatch = req.headers.get("if-none-match");
        if (matchesETag(ifNoneMatch, etag)) {
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("ETag", etag);
            headers.put("Cache-Control", "private, max-age=300");
            writeResponseHead(out, 304, "Not Modified", headers);
            out.flush();
            return;
        }

        ThumbnailResult result = provider.getThumbnail(file, maxDim);
        if (result == null || result.bytes == null || result.bytes.length == 0) {
            throw new HttpStatusException(404, "Not Found", "Thumbnail unavailable");
        }

        String contentType = (result.contentType != null && !result.contentType.isEmpty())
                ? result.contentType
                : "image/jpeg";
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", contentType);
        headers.put("Content-Disposition", "inline");
        headers.put("ETag", etag);
        headers.put("Cache-Control", "private, max-age=300");
        sendResponse(out, 200, "OK", headers, result.bytes);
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

    private void handleDownloadZip(HttpRequest req, BufferedInputStream in, OutputStream out)
            throws IOException, HttpStatusException {
        byte[] body = readBoundedBody(req, in, MAX_TEXT_BODY_BYTES);
        List<String> requestedPaths = parsePathsFromBody(req.headers.get("content-type"), body);
        if (requestedPaths.isEmpty()) {
            throw new HttpStatusException(400, "Bad Request", "Missing paths parameter");
        }

        List<File> targets = new ArrayList<>();
        Set<String> seenTargets = new LinkedHashSet<>();
        for (String rawPath : requestedPaths) {
            File target = resolveSafePath(rawPath, true, false);
            if (!target.exists()) {
                throw new HttpStatusException(404, "Not Found", "Path not found");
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
        writeResponseHead(out, 200, "OK", headers);

        ChunkedOutputStream chunkedOut = new ChunkedOutputStream(out);
        Set<String> usedTopNames = new HashSet<>();
        Set<String> activeDirCanons = new HashSet<>();
        Set<String> writtenEntryPaths = new HashSet<>();
        byte[] buf = new byte[STREAM_BUFFER_SIZE];
        BufferedOutputStream bufferedOut = new BufferedOutputStream(chunkedOut, STREAM_BUFFER_SIZE);
        ZipOutputStream zos = new ZipOutputStream(bufferedOut);
        try {
            for (File target : targets) {
                String entryName = target.getName();
                if (!usedTopNames.add(entryName)) {
                    String rel = toRelativePath(target);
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
        if (!canon.equals(rootCanonical) && !canon.startsWith(rootPrefix)) {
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

    private void handleUpload(HttpRequest req, BufferedInputStream in, OutputStream out)
            throws IOException, HttpStatusException {
        String rawDir = req.queryParams.get("path");
        String rawName = req.queryParams.get("name");
        String safeName = sanitizeFilename(rawName);
        File targetDir = resolveSafePath(rawDir, false);
        if (!targetDir.exists() || !targetDir.isDirectory()) {
            throw new HttpStatusException(404, "Not Found", "Target directory not found");
        }

        boolean chunked = isChunkedTransfer(req.headers.get("transfer-encoding"));
        long contentLength = -1;
        if (!chunked) {
            String clHeader = req.headers.get("content-length");
            if (clHeader == null) {
                throw new HttpStatusException(411, "Length Required", "Content-Length required");
            }
            try {
                contentLength = Long.parseLong(clHeader.trim());
                if (contentLength < 0) {
                    throw new HttpStatusException(400, "Bad Request", "Invalid Content-Length");
                }
            } catch (NumberFormatException e) {
                throw new HttpStatusException(400, "Bad Request", "Invalid Content-Length");
            }
        }

        String randHex = Long.toHexString(secureRandom.nextLong());
        File tempFile = new File(targetDir, UPLOAD_TEMP_PREFIX + randHex + UPLOAD_TEMP_SUFFIX);
        verifyInsideRoot(tempFile);

        long written = 0;
        boolean moved = false;
        try {
            try (FileOutputStream fos = new FileOutputStream(tempFile)) {
                if (chunked) {
                    written = streamChunkedTo(in, fos, -1);
                } else {
                    written = streamFixedTo(in, fos, contentLength);
                }
                fos.flush();
            }

            File finalFile;
            synchronized (renameLock) {
                finalFile = pickNonCollidingFile(targetDir, safeName);
                verifyInsideRoot(finalFile);
                try {
                    Files.move(tempFile.toPath(), finalFile.toPath(), StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicFallback) {
                    if (!tempFile.renameTo(finalFile)) {
                        Files.move(tempFile.toPath(), finalFile.toPath());
                    }
                }
                moved = true;
            }

            String json = "{\"ok\":true,\"name\":" + jsonString(finalFile.getName()) + ",\"size\":" + written + "}";
            sendJsonOk(out, json, null);
        } finally {
            if (!moved && tempFile.exists()) {
                tempFile.delete();
            }
        }
    }

    private void handleMkdir(HttpRequest req, BufferedInputStream in, OutputStream out)
            throws IOException, HttpStatusException {
        byte[] body = readBoundedBody(req, in, MAX_SMALL_BODY_BYTES);
        Map<String, String> params;
        try {
            params = parseJsonOrForm(req.headers.get("content-type"), body);
        } catch (HttpStatusException e) {
            sendJsonError(out, e.status, e.reason, e.getMessage(), true);
            return;
        }
        String rawDir = params.get("path");
        String rawName = params.get("name");
        String safeName = sanitizeFilename(rawName);
        File parentDir = resolveSafePath(rawDir, false);
        if (!parentDir.exists() || !parentDir.isDirectory()) {
            throw new HttpStatusException(404, "Not Found", "Parent directory not found");
        }
        File newDir = new File(parentDir, safeName);
        verifyInsideRoot(newDir);
        if (newDir.exists()) {
            throw new HttpStatusException(409, "Conflict", "Already exists");
        }
        if (!newDir.mkdir()) {
            throw new HttpStatusException(500, "Internal Server Error", "Failed to create directory");
        }
        sendJsonOk(out, "{\"ok\":true}", null);
    }

    private void handleDelete(HttpRequest req, BufferedInputStream in, OutputStream out)
            throws IOException, HttpStatusException {
        byte[] body = readBoundedBody(req, in, MAX_SMALL_BODY_BYTES);
        Map<String, String> params;
        try {
            params = parseJsonOrForm(req.headers.get("content-type"), body);
        } catch (HttpStatusException e) {
            sendJsonError(out, e.status, e.reason, e.getMessage(), true);
            return;
        }
        String rawPath = params.get("path");
        if (rawPath == null || rawPath.trim().isEmpty()) {
            throw new HttpStatusException(403, "Forbidden", "Cannot delete root directory");
        }
        File target = resolveSafePath(rawPath, true, true);
        if (!Files.isSymbolicLink(target.toPath()) && target.getCanonicalPath().equals(rootCanonical)) {
            throw new HttpStatusException(403, "Forbidden", "Cannot delete root directory");
        }
        if (!target.exists() && !Files.isSymbolicLink(target.toPath())) {
            throw new HttpStatusException(404, "Not Found", "Path not found");
        }
        deleteRecursively(target);
        sendJsonOk(out, "{\"ok\":true}", null);
    }

    private void deleteRecursively(File file) throws IOException, HttpStatusException {
        if (Files.isSymbolicLink(file.toPath())) {
            if (!file.delete()) {
                throw new IOException("Failed to delete symlink: " + file.getName());
            }
            return;
        }
        verifyInsideRoot(file);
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
        sendJsonOk(out, "{\"text\":" + jsonString(text) + "}", null);
    }

    private void handlePostText(HttpRequest req, BufferedInputStream in, OutputStream out)
            throws IOException, HttpStatusException {
        byte[] body = readBoundedBody(req, in, MAX_TEXT_BODY_BYTES);
        String contentType = req.headers.get("content-type");
        String text;
        if (contentType != null && contentType.toLowerCase(Locale.US).startsWith("text/plain")) {
            text = new String(body, StandardCharsets.UTF_8);
        } else {
            Map<String, String> params = parseJsonOrForm(contentType, body);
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
            throw new HttpStatusException(413, "Payload Too Large", "Text exceeds 64 KB limit");
        }
        if (!running) {
            throw new HttpStatusException(503, "Service Unavailable", "Server stopping");
        }
        this.sharedText = text;
        if (callback != null) {
            try {
                callback.onTextDropReceived(text);
            } catch (RuntimeException ignored) {
            }
        }
        sendJsonOk(out, "{\"ok\":true}", null);
    }

    // ==================== Path Security & File Helpers ====================

    private File resolveSafePath(String rawRelPath, boolean forbidRoot) throws HttpStatusException {
        return resolveSafePath(rawRelPath, forbidRoot, false);
    }

    private File resolveSafePath(String rawRelPath, boolean forbidRoot, boolean allowFinalSymlink)
            throws HttpStatusException {
        if (rawRelPath == null || rawRelPath.isEmpty()) {
            if (forbidRoot) {
                throw new HttpStatusException(403, "Forbidden", "Root path not allowed");
            }
            return rootDir;
        }
        if (rawRelPath.indexOf('\0') >= 0 || rawRelPath.indexOf('\\') >= 0) {
            throw new HttpStatusException(403, "Forbidden", "Invalid path");
        }
        String normalized = rawRelPath;
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        if (normalized.isEmpty()) {
            if (forbidRoot) {
                throw new HttpStatusException(403, "Forbidden", "Root path not allowed");
            }
            return rootDir;
        }
        String[] segments = normalized.split("/");
        File current = rootDir;
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg) || seg.indexOf('\0') >= 0) {
                throw new HttpStatusException(403, "Forbidden", "Path traversal denied");
            }
            current = new File(current, seg);
        }
        if (forbidRoot && current.equals(rootDir)) {
            throw new HttpStatusException(403, "Forbidden", "Root path not allowed");
        }
        if (allowFinalSymlink && Files.isSymbolicLink(current.toPath())) {
            File parent = current.getParentFile();
            if (parent == null) {
                throw new HttpStatusException(403, "Forbidden", "Invalid path");
            }
            verifyInsideRoot(parent);
            return current;
        }
        verifyInsideRoot(current);
        if (forbidRoot) {
            try {
                if (current.getCanonicalPath().equals(rootCanonical)) {
                    throw new HttpStatusException(403, "Forbidden", "Root path not allowed");
                }
            } catch (IOException e) {
                throw new HttpStatusException(403, "Forbidden", "Invalid path");
            }
        }
        return current;
    }

    private void verifyInsideRoot(File target) throws HttpStatusException {
        try {
            String canon = target.getCanonicalPath();
            if (!canon.equals(rootCanonical) && !canon.startsWith(rootPrefix)) {
                throw new HttpStatusException(403, "Forbidden", "Path outside root");
            }
        } catch (IOException e) {
            throw new HttpStatusException(403, "Forbidden", "Path validation failed");
        }
    }

    private static String sanitizeFilename(String rawName) throws HttpStatusException {
        if (rawName == null) {
            throw new HttpStatusException(400, "Bad Request", "Missing filename");
        }
        String name = rawName.trim();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            throw new HttpStatusException(400, "Bad Request", "Invalid filename");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || c == '\0' || c < 0x20) {
                throw new HttpStatusException(400, "Bad Request", "Invalid characters in filename");
            }
        }
        if (name.contains("..")) {
            throw new HttpStatusException(400, "Bad Request", "Invalid filename");
        }
        return name;
    }

    private static File pickNonCollidingFile(File dir, String name) {
        File candidate = new File(dir, name);
        if (!candidate.exists()) {
            return candidate;
        }
        int dot = name.lastIndexOf('.');
        String base = (dot > 0) ? name.substring(0, dot) : name;
        String ext = (dot > 0) ? name.substring(dot) : "";
        for (int i = 1; i < 10_000; i++) {
            candidate = new File(dir, base + " (" + i + ")" + ext);
            if (!candidate.exists()) {
                return candidate;
            }
        }
        return new File(dir, base + " (" + System.currentTimeMillis() + ")" + ext);
    }

    private String toRelativePath(File file) throws IOException {
        String canon = file.getCanonicalPath();
        if (canon.equals(rootCanonical)) {
            return "";
        }
        if (canon.startsWith(rootPrefix)) {
            return canon.substring(rootPrefix.length()).replace(File.separatorChar, '/');
        }
        return "";
    }

    private static String computeParentPath(String relPath) {
        if (relPath == null || relPath.isEmpty()) {
            return "";
        }
        int slash = relPath.lastIndexOf('/');
        return (slash < 0) ? "" : relPath.substring(0, slash);
    }

    // ==================== Host / Origin CSRF & DNS Rebinding Guards ====================

    private static boolean isAllowedHostHeader(String rawHost, int expectedPort) {
        String[] parsed = parseHostPort(rawHost);
        if (parsed == null) {
            return false;
        }
        String host = parsed[0];
        String portStr = parsed[1];
        if (!isLocalhostOrIpLiteral(host)) {
            return false;
        }
        if (portStr != null) {
            int port = parseStrictPort(portStr);
            if (port <= 0 || (expectedPort > 0 && port != expectedPort)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAllowedPostOrigin(HttpRequest req, String rawHost, int expectedPort) {
        String secFetchSite = req.headers.get("sec-fetch-site");
        if (secFetchSite != null) {
            String normalizedSfs = secFetchSite.trim().toLowerCase(Locale.US);
            if ("cross-site".equals(normalizedSfs)) {
                return false;
            }
        }
        String rawOrigin = req.headers.get("origin");
        if (rawOrigin == null) {
            return true;
        }
        String origin = rawOrigin.trim();
        if (origin.isEmpty() || "null".equalsIgnoreCase(origin)) {
            return false;
        }
        String originLower = origin.toLowerCase(Locale.US);
        String schemePrefix;
        int defaultOriginPort;
        if (originLower.startsWith("http://")) {
            schemePrefix = "http://";
            defaultOriginPort = 80;
        } else if (originLower.startsWith("https://")) {
            schemePrefix = "https://";
            defaultOriginPort = 443;
        } else {
            return false;
        }
        String authority = origin.substring(schemePrefix.length());
        if (authority.endsWith("/")) {
            authority = authority.substring(0, authority.length() - 1);
        }
        if (authority.indexOf('/') >= 0 || authority.indexOf('?') >= 0 || authority.indexOf('#') >= 0) {
            return false;
        }
        String[] originHostPort = parseHostPort(authority);
        if (originHostPort == null || !isLocalhostOrIpLiteral(originHostPort[0])) {
            return false;
        }
        int originPort = (originHostPort[1] != null) ? parseStrictPort(originHostPort[1]) : defaultOriginPort;
        if (originPort <= 0) {
            return false;
        }
        if (rawHost == null) {
            return expectedPort <= 0 || originPort == expectedPort;
        }
        String[] hostParsed = parseHostPort(rawHost);
        if (hostParsed == null) {
            return false;
        }
        int hostPort = (hostParsed[1] != null)
                ? parseStrictPort(hostParsed[1])
                : (expectedPort > 0 ? expectedPort : 80);
        return originHostPort[0].equalsIgnoreCase(hostParsed[0]) && originPort == hostPort;
    }

    private static String[] parseHostPort(String rawAuthority) {
        if (rawAuthority == null) {
            return null;
        }
        String s = rawAuthority.trim();
        if (s.isEmpty() || s.indexOf(' ') >= 0 || s.indexOf('\t') >= 0 || s.indexOf('@') >= 0) {
            return null;
        }
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close <= 1) {
                return null;
            }
            String ipv6 = s.substring(1, close);
            if (!isStrictIpv6Literal(ipv6)) {
                return null;
            }
            String rest = s.substring(close + 1);
            if (rest.isEmpty()) {
                return new String[]{"[" + ipv6.toLowerCase(Locale.US) + "]", null};
            }
            if (!rest.startsWith(":") || rest.length() <= 1) {
                return null;
            }
            return new String[]{"[" + ipv6.toLowerCase(Locale.US) + "]", rest.substring(1)};
        }
        int firstColon = s.indexOf(':');
        if (firstColon < 0) {
            return new String[]{s.toLowerCase(Locale.US), null};
        }
        if (s.indexOf(':', firstColon + 1) >= 0) {
            return null;
        }
        String host = s.substring(0, firstColon).toLowerCase(Locale.US);
        String port = s.substring(firstColon + 1);
        if (host.isEmpty() || port.isEmpty()) {
            return null;
        }
        return new String[]{host, port};
    }

    private static boolean isLocalhostOrIpLiteral(String normalizedHost) {
        if ("localhost".equals(normalizedHost)) {
            return true;
        }
        if (normalizedHost.startsWith("[") && normalizedHost.endsWith("]")) {
            return isStrictIpv6Literal(normalizedHost.substring(1, normalizedHost.length() - 1));
        }
        return isStrictIpv4Literal(normalizedHost);
    }

    private static boolean isStrictIpv4Literal(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) {
                return false;
            }
            int val = 0;
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
                val = val * 10 + (c - '0');
            }
            if (val > 255) {
                return false;
            }
        }
        return true;
    }

    private static boolean isStrictIpv6Literal(String addr) {
        if (addr.length() < 2 || addr.length() > 45 || addr.indexOf(':') < 0) {
            return false;
        }
        for (int i = 0; i < addr.length(); i++) {
            char c = addr.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex && c != ':' && c != '.') {
                return false;
            }
        }
        return true;
    }

    private static int parseStrictPort(String portStr) {
        if (portStr == null || portStr.isEmpty() || portStr.length() > 5) {
            return -1;
        }
        int val = 0;
        for (int i = 0; i < portStr.length(); i++) {
            char c = portStr.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            val = val * 10 + (c - '0');
        }
        return (val >= 1 && val <= 65535) ? val : -1;
    }

    // ==================== HTTP I/O ====================

    private static HttpRequest readRequestHead(Socket socket, BufferedInputStream in, int maxHeaderWaitMs)
            throws IOException, HttpStatusException {
        ByteArrayOutputStream headerBuf = new ByteArrayOutputStream(512);
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxHeaderWaitMs);
        int state = 0; // matches \r\n\r\n
        while (true) {
            if (in.available() == 0) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    throw new SocketTimeoutException("Request header deadline exceeded");
                }
                int remainingMs = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, (remainingNanos + 999_999L) / 1_000_000L));
                socket.setSoTimeout(remainingMs);
            }
            int b = in.read();
            if (b == -1) {
                break;
            }
            headerBuf.write(b);
            if (headerBuf.size() > MAX_HEADER_BYTES) {
                throw new HttpStatusException(431, "Request Header Fields Too Large", "Headers exceed 16 KB limit");
            }
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = (b == '\r') ? 1 : 0;
        }
        if (headerBuf.size() == 0) {
            return null;
        }

        String raw = new String(headerBuf.toByteArray(), StandardCharsets.ISO_8859_1);
        String[] lines = raw.split("\r\n");
        if (lines.length == 0 || lines[0].isEmpty()) {
            return null;
        }
        String[] reqLine = lines[0].split(" ");
        if (reqLine.length < 2) {
            throw new HttpStatusException(400, "Bad Request", "Malformed request line");
        }
        String method = reqLine[0].toUpperCase(Locale.US);
        String rawTarget = reqLine[1];

        String path = rawTarget;
        String query = "";
        int q = rawTarget.indexOf('?');
        if (q >= 0) {
            path = rawTarget.substring(0, q);
            query = rawTarget.substring(q + 1);
        }

        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
                String v = line.substring(colon + 1).trim();
                headers.put(k, v);
            }
        }

        Map<String, String> queryParams = parseQueryString(query);
        return new HttpRequest(method, path, queryParams, headers);
    }

    private static byte[] readBoundedBody(HttpRequest req, BufferedInputStream in, int maxBytes)
            throws IOException, HttpStatusException {
        boolean chunked = isChunkedTransfer(req.headers.get("transfer-encoding"));
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        if (chunked) {
            streamChunkedTo(in, baos, maxBytes);
            return baos.toByteArray();
        }
        String clHeader = req.headers.get("content-length");
        if (clHeader == null) {
            return new byte[0];
        }
        long cl;
        try {
            cl = Long.parseLong(clHeader.trim());
        } catch (NumberFormatException e) {
            throw new HttpStatusException(400, "Bad Request", "Invalid Content-Length");
        }
        if (cl < 0) {
            throw new HttpStatusException(400, "Bad Request", "Invalid Content-Length");
        }
        if (cl > maxBytes) {
            throw new HttpStatusException(413, "Payload Too Large", "Body exceeds limit");
        }
        streamFixedTo(in, baos, cl);
        return baos.toByteArray();
    }

    private static long streamFixedTo(InputStream in, OutputStream out, long length)
            throws IOException, HttpStatusException {
        byte[] buf = new byte[STREAM_BUFFER_SIZE];
        long remaining = length;
        long total = 0;
        while (remaining > 0) {
            int toRead = (int) Math.min(buf.length, remaining);
            int n = in.read(buf, 0, toRead);
            if (n < 0) {
                throw new HttpStatusException(400, "Bad Request", "Unexpected EOF in request body");
            }
            out.write(buf, 0, n);
            remaining -= n;
            total += n;
        }
        return total;
    }

    private static long streamChunkedTo(BufferedInputStream in, OutputStream out, int maxBytes)
            throws IOException, HttpStatusException {
        byte[] buf = new byte[STREAM_BUFFER_SIZE];
        long total = 0;
        while (true) {
            String sizeLine = readLineCrlf(in);
            if (sizeLine == null) {
                throw new HttpStatusException(400, "Bad Request", "Unexpected EOF in chunked body");
            }
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) {
                sizeLine = sizeLine.substring(0, semi);
            }
            int chunkSize;
            try {
                chunkSize = Integer.parseInt(sizeLine.trim(), 16);
            } catch (NumberFormatException e) {
                throw new HttpStatusException(400, "Bad Request", "Invalid chunk size");
            }
            if (chunkSize < 0) {
                throw new HttpStatusException(400, "Bad Request", "Negative chunk size");
            }
            if (chunkSize == 0) {
                // Consume trailing CRLF (and optional trailer headers)
                while (true) {
                    String trailer = readLineCrlf(in);
                    if (trailer == null || trailer.isEmpty()) {
                        break;
                    }
                }
                return total;
            }
            if (maxBytes >= 0 && total + chunkSize > maxBytes) {
                throw new HttpStatusException(413, "Payload Too Large", "Body exceeds limit");
            }
            int remaining = chunkSize;
            while (remaining > 0) {
                int toRead = Math.min(buf.length, remaining);
                int n = in.read(buf, 0, toRead);
                if (n < 0) {
                    throw new HttpStatusException(400, "Bad Request", "Unexpected EOF in chunk");
                }
                out.write(buf, 0, n);
                remaining -= n;
                total += n;
            }
            // Consume chunk trailing CRLF
            String crlf = readLineCrlf(in);
            if (crlf == null) {
                throw new HttpStatusException(400, "Bad Request", "Missing chunk CRLF");
            }
        }
    }

    private static String readLineCrlf(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        int prev = -1;
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                byte[] bytes = baos.toByteArray();
                int len = bytes.length;
                if (prev == '\r' && len > 0) {
                    len--;
                }
                return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
            }
            baos.write(b);
            if (baos.size() > 4096) {
                throw new IOException("Chunk line too long");
            }
            prev = b;
        }
        return baos.size() == 0 ? null : new String(baos.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static boolean isChunkedTransfer(String te) {
        return te != null && te.toLowerCase(Locale.US).contains("chunked");
    }

    private static void sendJsonOk(OutputStream out, String json, Map<String, String> extraHeaders) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json; charset=utf-8");
        headers.put("Cache-Control", "no-store");
        if (extraHeaders != null) {
            headers.putAll(extraHeaders);
        }
        sendResponse(out, 200, "OK", headers, json.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendJsonError(OutputStream out, int status, String reason, String message, boolean isApi)
            throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json; charset=utf-8");
        if (isApi) {
            headers.put("Cache-Control", "no-store");
        }
        String body = "{\"error\":" + jsonString(message != null ? message : reason) + "}";
        sendResponse(out, status, reason, headers, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendResponse(OutputStream out, int status, String reason, Map<String, String> headers, byte[] body)
            throws IOException {
        headers.put("Content-Length", String.valueOf(body.length));
        writeResponseHead(out, status, reason, headers);
        if (body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    private static void writeResponseHead(OutputStream out, int status, String reason, Map<String, String> headers)
            throws IOException {
        StringBuilder sb = new StringBuilder(256);
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        sb.append("X-Content-Type-Options: nosniff\r\n");
        sb.append("Connection: close\r\n");
        for (Map.Entry<String, String> e : headers.entrySet()) {
            sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    // ==================== Parsing & Escaping ====================

    private static Map<String, String> parseQueryString(String query) throws HttpStatusException {
        Map<String, String> map = new LinkedHashMap<>();
        if (query == null || query.isEmpty()) {
            return map;
        }
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String rawKey = (eq >= 0) ? pair.substring(0, eq) : pair;
            String rawVal = (eq >= 0) ? pair.substring(eq + 1) : "";
            String key = urlDecodeStrict(rawKey);
            String val = urlDecodeStrict(rawVal);
            map.put(key, val);
        }
        return map;
    }

    private static String urlDecodeStrict(String s) throws HttpStatusException {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            throw new HttpStatusException(400, "Bad Request", "Malformed URL encoding");
        }
    }

    private static Map<String, String> parseJsonOrForm(String contentType, byte[] body) throws HttpStatusException {
        String raw = new String(body, StandardCharsets.UTF_8).trim();
        if (raw.isEmpty()) {
            return Collections.emptyMap();
        }
        if ((contentType != null && contentType.toLowerCase(Locale.US).contains("application/json"))
                || raw.startsWith("{")) {
            return parseFlatJsonObject(raw);
        }
        return parseQueryString(raw);
    }

    private static List<String> parsePathsFromBody(String contentType, byte[] body) throws HttpStatusException {
        String raw = new String(body, StandardCharsets.UTF_8);
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return Collections.emptyList();
        }
        if ((contentType != null && contentType.toLowerCase(Locale.US).contains("application/json"))
                || trimmed.startsWith("{")) {
            return parsePathsFromJson(trimmed);
        }
        List<String> paths = new ArrayList<>();
        String[] pairs = raw.split("&");
        for (String pair : pairs) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String rawKey = (eq >= 0) ? pair.substring(0, eq) : pair;
            String rawVal = (eq >= 0) ? pair.substring(eq + 1) : "";
            String key = urlDecodeStrict(rawKey);
            String val = urlDecodeStrict(rawVal);
            if ("paths".equals(key)) {
                appendSplitPaths(val, paths);
            }
        }
        return paths;
    }

    private static List<String> parsePathsFromJson(String json) throws HttpStatusException {
        List<String> paths = new ArrayList<>();
        int[] pos = new int[]{0};
        skipWs(json, pos);
        if (pos[0] >= json.length() || json.charAt(pos[0]) != '{') {
            throw new HttpStatusException(400, "Bad Request", "Expected JSON object");
        }
        pos[0]++;
        skipWs(json, pos);
        if (pos[0] < json.length() && json.charAt(pos[0]) == '}') {
            return paths;
        }
        while (pos[0] < json.length()) {
            skipWs(json, pos);
            String key = readJsonString(json, pos);
            skipWs(json, pos);
            if (pos[0] >= json.length() || json.charAt(pos[0]) != ':') {
                throw new HttpStatusException(400, "Bad Request", "Expected ':' in JSON");
            }
            pos[0]++;
            skipWs(json, pos);
            if ("paths".equals(key) && pos[0] < json.length() && json.charAt(pos[0]) == '[') {
                pos[0]++;
                skipWs(json, pos);
                if (pos[0] < json.length() && json.charAt(pos[0]) == ']') {
                    pos[0]++;
                } else {
                    while (true) {
                        skipWs(json, pos);
                        paths.add(readJsonString(json, pos));
                        skipWs(json, pos);
                        if (pos[0] < json.length() && json.charAt(pos[0]) == ',') {
                            pos[0]++;
                            continue;
                        }
                        if (pos[0] < json.length() && json.charAt(pos[0]) == ']') {
                            pos[0]++;
                            break;
                        }
                        throw new HttpStatusException(400, "Bad Request", "Malformed JSON array");
                    }
                }
            } else if ("paths".equals(key)) {
                String val = readJsonValueAsString(json, pos);
                appendSplitPaths(val, paths);
            } else {
                readJsonValueAsString(json, pos);
            }
            skipWs(json, pos);
            if (pos[0] < json.length() && json.charAt(pos[0]) == ',') {
                pos[0]++;
                continue;
            }
            if (pos[0] < json.length() && json.charAt(pos[0]) == '}') {
                return paths;
            }
            throw new HttpStatusException(400, "Bad Request", "Malformed JSON object");
        }
        throw new HttpStatusException(400, "Bad Request", "Unterminated JSON object");
    }

    private static void appendSplitPaths(String val, List<String> out) {
        if (val == null) {
            return;
        }
        if (val.isEmpty()) {
            out.add("");
            return;
        }
        String[] lines = val.split("\r?\n");
        for (String line : lines) {
            out.add(line);
        }
    }

    /**
     * Minimal, strict JSON object parser for flat string key-value pairs.
     */
    private static Map<String, String> parseFlatJsonObject(String json) throws HttpStatusException {
        Map<String, String> map = new LinkedHashMap<>();
        int[] pos = new int[]{0};
        skipWs(json, pos);
        if (pos[0] >= json.length() || json.charAt(pos[0]) != '{') {
            throw new HttpStatusException(400, "Bad Request", "Expected JSON object");
        }
        pos[0]++;
        skipWs(json, pos);
        if (pos[0] < json.length() && json.charAt(pos[0]) == '}') {
            return map;
        }
        while (pos[0] < json.length()) {
            skipWs(json, pos);
            String key = readJsonString(json, pos);
            skipWs(json, pos);
            if (pos[0] >= json.length() || json.charAt(pos[0]) != ':') {
                throw new HttpStatusException(400, "Bad Request", "Expected ':' in JSON");
            }
            pos[0]++;
            skipWs(json, pos);
            String val = readJsonValueAsString(json, pos);
            map.put(key, val);
            skipWs(json, pos);
            if (pos[0] < json.length() && json.charAt(pos[0]) == ',') {
                pos[0]++;
                continue;
            }
            if (pos[0] < json.length() && json.charAt(pos[0]) == '}') {
                return map;
            }
            throw new HttpStatusException(400, "Bad Request", "Malformed JSON object");
        }
        throw new HttpStatusException(400, "Bad Request", "Unterminated JSON object");
    }

    private static void skipWs(String s, int[] pos) {
        while (pos[0] < s.length()) {
            char c = s.charAt(pos[0]);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                pos[0]++;
            } else {
                break;
            }
        }
    }

    private static String readJsonValueAsString(String s, int[] pos) throws HttpStatusException {
        if (pos[0] >= s.length()) {
            throw new HttpStatusException(400, "Bad Request", "Unexpected end of JSON");
        }
        char c = s.charAt(pos[0]);
        if (c == '"') {
            return readJsonString(s, pos);
        }
        int start = pos[0];
        while (pos[0] < s.length()) {
            char ch = s.charAt(pos[0]);
            if (ch == ',' || ch == '}' || ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') {
                break;
            }
            pos[0]++;
        }
        String token = s.substring(start, pos[0]);
        return "null".equals(token) ? "" : token;
    }

    private static String readJsonString(String s, int[] pos) throws HttpStatusException {
        if (pos[0] >= s.length() || s.charAt(pos[0]) != '"') {
            throw new HttpStatusException(400, "Bad Request", "Expected JSON string");
        }
        pos[0]++;
        StringBuilder sb = new StringBuilder();
        while (pos[0] < s.length()) {
            char c = s.charAt(pos[0]++);
            if (c == '"') {
                return sb.toString();
            }
            if (c == '\\') {
                if (pos[0] >= s.length()) {
                    throw new HttpStatusException(400, "Bad Request", "Unterminated escape");
                }
                char esc = s.charAt(pos[0]++);
                switch (esc) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (pos[0] + 4 > s.length()) {
                            throw new HttpStatusException(400, "Bad Request", "Invalid unicode escape");
                        }
                        try {
                            int code = Integer.parseInt(s.substring(pos[0], pos[0] + 4), 16);
                            sb.append((char) code);
                            pos[0] += 4;
                        } catch (NumberFormatException e) {
                            throw new HttpStatusException(400, "Bad Request", "Invalid unicode escape");
                        }
                        break;
                    default:
                        throw new HttpStatusException(400, "Bad Request", "Unknown escape: \\" + esc);
                }
            } else {
                sb.append(c);
            }
        }
        throw new HttpStatusException(400, "Bad Request", "Unterminated JSON string");
    }

    static String jsonString(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '<': sb.append("\\u003c"); break;
                case '>': sb.append("\\u003e"); break;
                case '&': sb.append("\\u0026"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static String buildContentDisposition(String filename) {
        StringBuilder ascii = new StringBuilder(filename.length());
        for (int i = 0; i < filename.length(); i++) {
            char c = filename.charAt(i);
            if (c >= 0x20 && c <= 0x7E && c != '"' && c != '\\' && c != ';') {
                ascii.append(c);
            } else {
                ascii.append('_');
            }
        }
        byte[] utf8 = filename.getBytes(StandardCharsets.UTF_8);
        StringBuilder encoded = new StringBuilder(utf8.length * 3);
        for (byte b : utf8) {
            int v = b & 0xFF;
            if ((v >= 'A' && v <= 'Z') || (v >= 'a' && v <= 'z') || (v >= '0' && v <= '9')
                    || v == '-' || v == '.' || v == '_' || v == '~') {
                encoded.append((char) v);
            } else {
                encoded.append('%');
                encoded.append(Character.toUpperCase(Character.forDigit((v >>> 4) & 0xF, 16)));
                encoded.append(Character.toUpperCase(Character.forDigit(v & 0xF, 16)));
            }
        }
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
    }

    private static String guessContentType(String name) {
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".txt") || lower.endsWith(".log") || lower.endsWith(".md")) return "text/plain; charset=utf-8";
        if (lower.endsWith(".json")) return "application/json; charset=utf-8";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".epub")) return "application/epub+zip";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".bmp")) return "image/bmp";
        if (lower.endsWith(".heic") || lower.endsWith(".heif")) return "image/heic";
        if (lower.endsWith(".mp4") || lower.endsWith(".m4v")) return "video/mp4";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".3gp")) return "video/3gpp";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".flac")) return "audio/flac";
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".ogg") || lower.endsWith(".opus")) return "audio/ogg";
        if (lower.endsWith(".aac")) return "audio/aac";
        if (lower.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }

    private static boolean isSafeInlineMediaType(String contentType) {
        if (contentType == null || contentType.isEmpty()) {
            return false;
        }
        String base = contentType.toLowerCase(Locale.US);
        int semi = base.indexOf(';');
        if (semi >= 0) {
            base = base.substring(0, semi);
        }
        base = base.trim();
        return "image/png".equals(base)
                || "image/jpeg".equals(base)
                || "image/webp".equals(base)
                || "image/gif".equals(base)
                || "image/bmp".equals(base)
                || "image/heic".equals(base)
                || base.startsWith("audio/")
                || base.startsWith("video/");
    }

    static String getMediaKind(String name) {
        if (name == null) {
            return "";
        }
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return "";
        }
        String ext = name.substring(dot + 1).toLowerCase(Locale.US);
        switch (ext) {
            case "jpg":
            case "jpeg":
            case "png":
            case "webp":
            case "gif":
            case "bmp":
            case "heic":
            case "heif":
                return "image";
            case "mp4":
            case "m4v":
            case "webm":
            case "mov":
            case "mkv":
            case "3gp":
                return "video";
            case "mp3":
            case "m4a":
            case "flac":
            case "wav":
            case "ogg":
            case "opus":
            case "aac":
                return "audio";
            default:
                return "";
        }
    }

    private static boolean isThumbnailCandidate(String name) {
        return !getMediaKind(name).isEmpty();
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ==================== Self-Contained Web SPA ====================

    private static String buildSpaHtml(boolean locked, boolean authed) {
        return "<!DOCTYPE html>\n"
            + "<html lang=\"en\">\n"
            + "<head>\n"
            + "<meta charset=\"utf-8\">\n"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">\n"
            + "<title>Kompakt File Transfer</title>\n"
            + "<style>\n"
            + "*{box-sizing:border-box}\n"
            + "body{margin:0;padding:16px;font-family:system-ui,-apple-system,sans-serif;background:#fff;color:#000;max-width:900px;margin-left:auto;margin-right:auto}\n"
            + "h1{font-size:20px;margin:0 0 12px;border-bottom:2px solid #000;padding-bottom:8px;display:flex;justify-content:space-between;align-items:center;gap:8px}\n"
            + "h1>span:first-child{min-width:0;overflow-wrap:break-word}\n"
            + "button,input,textarea{font:inherit;color:#000;background:#fff;border:1.5px solid #000;padding:6px 12px;border-radius:4px}\n"
            + "button{cursor:pointer;font-weight:600}\n"
            + "button:hover{background:#000;color:#fff}\n"
            + "button.secondary{border-width:1px;font-weight:500}\n"
            + ".head-btns,.top-actions{display:flex;gap:8px;align-items:center;flex-shrink:0}\n"
            + ".icon-btn{display:inline-flex;align-items:center;justify-content:center;width:34px;height:34px;padding:0}\n"
            + ".crumbs{font-size:14px;margin-bottom:12px;padding:6px 10px;border:1px solid #000;border-radius:4px;overflow-wrap:anywhere;word-break:normal;line-height:1.4}\n"
            + ".crumbs a{color:#000;font-weight:600;text-decoration:underline;cursor:pointer}\n"
            + ".progress-wrap{display:none;margin:0 0 10px;border:1px solid #000;height:18px;border-radius:3px;overflow:hidden}\n"
            + ".progress-bar{height:100%;width:0%;background:#000;transition:width .1s}\n"
            + ".toolbar{min-height:36px;display:flex;align-items:center;gap:8px;margin-bottom:10px;white-space:nowrap;overflow-x:auto;overflow-y:hidden}\n"
            + ".toolbar-group{display:flex;align-items:center;gap:8px;width:100%;min-height:36px;flex-wrap:nowrap}\n"
            + ".toolbar-group button{padding:6px 12px;line-height:1.2;border-width:1.5px;flex-shrink:0}\n"
            + ".status{font-size:13px;min-height:18px;margin-left:auto;line-height:1.2;min-width:0;overflow:hidden;text-overflow:ellipsis}\n"
            + "table.file-table{width:100%;border-collapse:collapse;table-layout:fixed;font-size:14px;margin-bottom:20px}\n"
            + "th,td{text-align:left;padding:8px 6px;border-bottom:1px solid #ccc;vertical-align:middle}\n"
            + "th{border-bottom:2px solid #000;font-size:12px;text-transform:uppercase}\n"
            + "th.sort-th{cursor:pointer;user-select:none;-webkit-user-select:none;white-space:nowrap}\n"
            + "th.sort-th:hover{text-decoration:underline}\n"
            + "th.sort-th:focus-visible{outline:1.5px solid #000;outline-offset:-2px}\n"
            + ".sort-ind{display:inline-block;margin-left:4px;font-size:10px}\n"
            + ".chk-col{width:32px;text-align:center}\n"
            + ".name-col{width:auto}\n"
            + ".size-col{width:88px}\n"
            + ".mtime-col{width:172px}\n"
            + ".actions-col{width:160px;text-align:right}\n"
            + "input[type=\"checkbox\"]{width:16px;height:16px;padding:0;margin:0;accent-color:#000;cursor:pointer;vertical-align:middle}\n"
            + ".name-cell{display:flex;align-items:center;gap:10px;min-width:0}\n"
            + ".thumb-wrap{width:36px;height:36px;flex:0 0 36px;border:1px solid #000;border-radius:3px;overflow:hidden;display:inline-flex;align-items:center;justify-content:center;background:#fff;cursor:pointer}\n"
            + ".thumb{width:100%;height:100%;object-fit:cover;display:block}\n"
            + ".thumb-badge{font-size:10px;font-weight:700;letter-spacing:.5px;color:#000}\n"
            + ".name-link{display:block;flex:1 1 auto;min-width:0;color:#000;text-decoration:none;font-weight:600;cursor:pointer;overflow-wrap:anywhere;word-break:normal;line-height:1.3}\n"
            + ".name-link:hover{text-decoration:underline}\n"
            + ".num{font-variant-numeric:tabular-nums;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}\n"
            + ".actions{white-space:nowrap;text-align:right}\n"
            + ".actions a,.actions button{margin-left:4px;font-size:12px;padding:3px 8px;text-decoration:none;color:#000;border:1px solid #000;border-radius:3px;display:inline-block}\n"
            + ".actions a:hover,.actions button:hover{background:#000;color:#fff}\n"
            + ".modal-backdrop{position:fixed;inset:0;background:rgba(0,0,0,0.45);display:flex;align-items:center;justify-content:center;padding:16px;z-index:100}\n"
            + ".modal-box{background:#fff;border:2px solid #000;border-radius:6px;padding:14px;width:100%;max-width:520px;max-height:90vh;overflow-y:auto}\n"
            + ".modal-head{display:flex;justify-content:space-between;align-items:center;gap:8px;margin:0 0 10px;padding-bottom:8px;border-bottom:1.5px solid #000}\n"
            + ".modal-head h2{font-size:16px;margin:0}\n"
            + ".modal-actions{display:flex;gap:8px;flex-wrap:wrap;align-items:center}\n"
            + "#previewModal .modal-box{max-width:760px}\n"
            + ".preview-head-info{display:flex;align-items:center;gap:10px;min-width:0;flex:1}\n"
            + ".preview-title{font-size:16px;margin:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}\n"
            + ".preview-counter{font-size:12px;font-variant-numeric:tabular-nums;white-space:nowrap}\n"
            + ".preview-head-btns{display:flex;gap:6px;align-items:center;flex-shrink:0}\n"
            + ".preview-head-btns a,.preview-head-btns button{font-size:12px;padding:4px 8px;text-decoration:none;color:#000;border:1px solid #000;border-radius:3px;background:#fff;cursor:pointer;font-weight:600}\n"
            + ".preview-head-btns a:hover,.preview-head-btns button:hover:not(:disabled){background:#000;color:#fff}\n"
            + ".preview-head-btns button:disabled{opacity:.35;cursor:default}\n"
            + ".preview-head-btns .icon-btn{width:30px;height:30px;padding:0;font-size:20px;line-height:1}\n"
            + ".preview-body{display:flex;flex-direction:column;align-items:center;justify-content:center;gap:12px;min-height:100px}\n"
            + ".preview-media{max-width:100%;max-height:70vh;object-fit:contain;display:block;border:1px solid #000;background:#fff}\n"
            + "video.preview-media{background:#000}\n"
            + ".preview-art{width:256px;height:256px;max-width:100%;object-fit:contain;border:1px solid #000;display:block;background:#fff}\n"
            + "textarea{width:100%;min-height:110px;resize:vertical;margin-bottom:8px}\n"
            + ".pin-box{max-width:320px;margin:60px auto;border:2px solid #000;border-radius:6px;padding:20px;text-align:center}\n"
            + ".pin-box input{width:100%;text-align:center;font-size:20px;letter-spacing:4px;margin:12px 0}\n"
            + ".err{color:#b00020;font-size:13px;min-height:18px;margin-top:6px}\n"
            + ".hidden{display:none !important}\n"
            + "@media (max-width:680px){\n"
            + "  body{padding:12px}\n"
            + "  h1{font-size:18px}\n"
            + "  table.file-table,table.file-table thead,table.file-table tbody{display:block;width:100%}\n"
            + "  table.file-table thead tr{display:flex;align-items:center;gap:8px;border-bottom:2px solid #000;padding:6px 0}\n"
            + "  table.file-table thead th{border:0;padding:2px 4px;width:auto}\n"
            + "  table.file-table thead th.chk-col{flex:0 0 24px;padding:0;text-align:center}\n"
            + "  table.file-table thead th.name-col{flex:1 1 auto;padding-left:0}\n"
            + "  table.file-table thead th.size-col,table.file-table thead th.mtime-col{flex:0 0 auto}\n"
            + "  table.file-table thead th.actions-col{display:none}\n"
            + "  table.file-table tbody tr.up-row{display:flex;align-items:center;gap:8px;padding:10px 0;border-bottom:1px solid #ccc}\n"
            + "  table.file-table tbody tr.up-row td{border:0;padding:0;width:auto}\n"
            + "  table.file-table tbody tr.up-row td.chk-col{flex:0 0 24px}\n"
            + "  table.file-table tbody tr.up-row td.name-col{flex:1 1 auto;min-width:0}\n"
            + "  table.file-table tbody tr.empty-row{display:block;padding:12px 0;border-bottom:1px solid #ccc}\n"
            + "  table.file-table tbody tr.empty-row td{display:block;border:0;padding:0;width:auto}\n"
            + "  table.file-table tbody tr.entry-row{display:flex;flex-wrap:wrap;align-items:center;column-gap:8px;row-gap:6px;padding:10px 0;border-bottom:1px solid #ccc}\n"
            + "  table.file-table tbody tr.entry-row td{border:0;padding:0;width:auto}\n"
            + "  table.file-table tbody tr.entry-row td.chk-col{flex:0 0 24px;text-align:center}\n"
            + "  table.file-table tbody tr.entry-row td.name-col{flex:1 1 calc(100% - 38px);min-width:0}\n"
            + "  table.file-table tbody tr.entry-row td.size-col{font-size:12px;color:#444;padding-left:32px;overflow:visible}\n"
            + "  table.file-table tbody tr.entry-row td.size-col.size-empty{display:none}\n"
            + "  table.file-table tbody tr.entry-row td.mtime-col{font-size:12px;color:#444;overflow:visible}\n"
            + "  table.file-table tbody tr.entry-row td.size-col.size-empty+td.mtime-col{padding-left:32px}\n"
            + "  table.file-table tbody tr.entry-row td.size-col:not(.size-empty)+td.mtime-col:not(:empty)::before{content:\"\\00b7\";margin-right:8px}\n"
            + "  table.file-table tbody tr.entry-row td.actions-col{margin-left:auto;text-align:right;display:flex;align-items:center;gap:6px}\n"
            + "  table.file-table tbody tr.entry-row td.actions-col a,table.file-table tbody tr.entry-row td.actions-col button{margin-left:0;padding:3px 7px}\n"
            + "  #previewModal .modal-head{flex-wrap:wrap}\n"
            + "  .preview-head-info{flex:1 1 100%;justify-content:space-between}\n"
            + "  .preview-head-btns{width:100%;justify-content:flex-end}\n"
            + "}\n"
            + "@media (max-width:390px){\n"
            + "  table.file-table tbody tr.entry-row td.size-col,table.file-table tbody tr.entry-row td.size-col.size-empty+td.mtime-col{padding-left:0}\n"
            + "}\n"
            + "</style>\n"
            + "</head>\n"
            + "<body>\n"
            + "<div id=\"pinView\" class=\"" + ((locked && !authed) ? "" : "hidden") + "\">\n"
            + "  <div class=\"pin-box\">\n"
            + "    <h2>Kompakt File Transfer</h2>\n"
            + "    <div>Enter PIN shown on device</div>\n"
            + "    <form id=\"pinForm\">\n"
            + "      <input id=\"pinInput\" type=\"password\" inputmode=\"numeric\" autocomplete=\"one-time-code\" placeholder=\"PIN\" required>\n"
            + "      <button type=\"submit\" style=\"width:100%\">Unlock</button>\n"
            + "    </form>\n"
            + "    <div id=\"pinErr\" class=\"err\"></div>\n"
            + "  </div>\n"
            + "</div>\n"
            + "<div id=\"appView\" class=\"" + ((locked && !authed) ? "hidden" : "") + "\">\n"
            + "  <h1><span>Kompakt File Transfer</span><span class=\"head-btns top-actions\">"
            + "<button class=\"secondary icon-btn\" id=\"clipboardBtn\" title=\"Clipboard / Text Drop\" aria-label=\"Clipboard / Text Drop\"><svg width=\"18\" height=\"18\" viewBox=\"0 0 24 24\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\"><path d=\"M16 4h2a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h2\"/><rect x=\"8\" y=\"2\" width=\"8\" height=\"4\" rx=\"1\" ry=\"1\"/></svg></button>"
            + "<button class=\"secondary icon-btn\" id=\"uploadBtn\" title=\"Upload files\" aria-label=\"Upload files\"><svg width=\"18\" height=\"18\" viewBox=\"0 0 24 24\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\"><line x1=\"12\" y1=\"5\" x2=\"12\" y2=\"19\"/><line x1=\"5\" y1=\"12\" x2=\"19\" y2=\"12\"/></svg></button>"
            + "<button class=\"secondary icon-btn\" id=\"refreshBtn\" title=\"Refresh\" aria-label=\"Refresh\"><svg width=\"18\" height=\"18\" viewBox=\"0 0 24 24\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\"><polyline points=\"23 4 23 10 17 10\"/><path d=\"M20.49 15a9 9 0 1 1-2.12-9.36L23 10\"/></svg></button>"
            + "</span></h1>\n"
            + "  <div id=\"crumbs\" class=\"crumbs\"></div>\n"
            + "  <input id=\"fileInput\" type=\"file\" multiple class=\"hidden\">\n"
            + "  <div class=\"toolbar\">\n"
            + "    <div id=\"normalToolbar\" class=\"toolbar-group\">\n"
            + "      <button id=\"mkdirBtn\">+ New Folder</button>\n"
            + "      <span id=\"status\" class=\"status\"></span>\n"
            + "    </div>\n"
            + "    <div id=\"selBar\" class=\"toolbar-group hidden\">\n"
            + "      <strong id=\"selCount\">0 selected</strong>\n"
            + "      <button id=\"selDownloadBtn\">Download</button>\n"
            + "      <button id=\"selDeleteBtn\">Delete</button>\n"
            + "      <button id=\"selClearBtn\" class=\"secondary\">Clear</button>\n"
            + "    </div>\n"
            + "  </div>\n"
            + "  <div id=\"progWrap\" class=\"progress-wrap\"><div id=\"progBar\" class=\"progress-bar\"></div></div>\n"
            + "  <table class=\"file-table\">\n"
            + "    <thead><tr><th class=\"chk-col\"><input type=\"checkbox\" id=\"selectAll\" aria-label=\"Select all\"></th><th class=\"sort-th name-col\" data-sort=\"name\" role=\"button\" tabindex=\"0\" aria-sort=\"ascending\">Name<span class=\"sort-ind\"></span></th><th class=\"sort-th size-col\" data-sort=\"size\" role=\"button\" tabindex=\"0\" aria-sort=\"none\">Size<span class=\"sort-ind\"></span></th><th class=\"sort-th mtime-col\" data-sort=\"mtime\" role=\"button\" tabindex=\"0\" aria-sort=\"none\">Modified<span class=\"sort-ind\"></span></th><th class=\"actions-col\">Actions</th></tr></thead>\n"
            + "    <tbody id=\"fileList\"></tbody>\n"
            + "  </table>\n"
            + "  <div id=\"clipboardModal\" class=\"modal-backdrop hidden\" role=\"dialog\" aria-modal=\"true\" aria-labelledby=\"clipboardTitle\">\n"
            + "    <div class=\"modal-box\">\n"
            + "      <div class=\"modal-head\">\n"
            + "        <h2 id=\"clipboardTitle\">Clipboard / Text Drop</h2>\n"
            + "        <button id=\"closeClipboardBtn\" class=\"secondary icon-btn\" title=\"Close\" aria-label=\"Close\" style=\"font-size:20px;line-height:1\">&times;</button>\n"
            + "      </div>\n"
            + "      <textarea id=\"textDrop\" placeholder=\"Type or paste text to share with your Kompakt...\"></textarea>\n"
            + "      <div class=\"modal-actions\">\n"
            + "        <button id=\"sendTextBtn\">Send to Device</button>\n"
            + "        <button id=\"loadTextBtn\" class=\"secondary\">Load from Device</button>\n"
            + "        <button id=\"copyTextBtn\" class=\"secondary\">Copy</button>\n"
            + "        <span id=\"textStatus\" class=\"status\"></span>\n"
            + "      </div>\n"
            + "    </div>\n"
            + "  </div>\n"
            + "  <div id=\"previewModal\" class=\"modal-backdrop hidden\" role=\"dialog\" aria-modal=\"true\" aria-labelledby=\"previewTitle\">\n"
            + "    <div class=\"modal-box\">\n"
            + "      <div class=\"modal-head\">\n"
            + "        <div class=\"preview-head-info\">\n"
            + "          <h2 id=\"previewTitle\" class=\"preview-title\"></h2>\n"
            + "          <span id=\"previewCounter\" class=\"preview-counter\"></span>\n"
            + "        </div>\n"
            + "        <div class=\"preview-head-btns\">\n"
            + "          <button id=\"prevMediaBtn\" type=\"button\" title=\"Previous\">Prev</button>\n"
            + "          <button id=\"nextMediaBtn\" type=\"button\" title=\"Next\">Next</button>\n"
            + "          <a id=\"previewDownloadLink\" href=\"#\">Download</a>\n"
            + "          <button id=\"closePreviewBtn\" class=\"secondary icon-btn\" type=\"button\" title=\"Close\" aria-label=\"Close\">&times;</button>\n"
            + "        </div>\n"
            + "      </div>\n"
            + "      <div id=\"previewBody\" class=\"preview-body\"></div>\n"
            + "    </div>\n"
            + "  </div>\n"
            + "</div>\n"
            + "<script>\n"
            + "(function(){\n"
            + "  var curPath = null;\n"
            + "  var curParent = '';\n"
            + "  var authed = " + (authed ? "true" : "false") + ";\n"
            + "  var selected = {};\n"
            + "  var currentEntries = [];\n"
            + "  var rawEntries = [];\n"
            + "  var previewList = [];\n"
            + "  var previewIndex = -1;\n"
            + "  var sortKey = 'name';\n"
            + "  var sortDir = 'asc';\n"
            + "  try{\n"
            + "    var savedSort=JSON.parse(localStorage.getItem('epod_ft_sort')||'null');\n"
            + "    if(savedSort&&(savedSort.key==='name'||savedSort.key==='size'||savedSort.key==='mtime')&&(savedSort.dir==='asc'||savedSort.dir==='desc')){\n"
            + "      sortKey=savedSort.key;sortDir=savedSort.dir;\n"
            + "    }\n"
            + "  }catch(e){}\n"
            + "  var textStatusTimer = null;\n"
            + "  function $(id){return document.getElementById(id);}\n"
            + "  function escHtml(s){return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/\"/g,'&quot;').replace(/'/g,'&#39;');}\n"
            + "  function fmtSize(n){if(n<1024)return n+' B';if(n<1048576)return (n/1024).toFixed(1)+' KB';if(n<1073741824)return (n/1048576).toFixed(1)+' MB';return (n/1073741824).toFixed(2)+' GB';}\n"
            + "  function fmtDate(ms){if(!ms)return '';var d=new Date(ms);return d.toLocaleDateString()+' '+d.toLocaleTimeString([],{hour:'2-digit',minute:'2-digit'});}\n"
            + "  function setStatus(msg){$('status').textContent=msg||'';}\n"
            + "  function setTextStatus(msg,autoClear){\n"
            + "    if(textStatusTimer){clearTimeout(textStatusTimer);textStatusTimer=null;}\n"
            + "    $('textStatus').textContent=msg||'';\n"
            + "    if(msg&&autoClear){textStatusTimer=setTimeout(function(){$('textStatus').textContent='';textStatusTimer=null;},2000);}\n"
            + "  }\n"
            + "  function closeClipboard(){$('clipboardModal').classList.add('hidden');setTextStatus('',false);}\n"
            + "  function openClipboard(){setTextStatus('',false);$('clipboardModal').classList.remove('hidden');$('textDrop').focus();loadText(false);}\n"
            + "  function mediaKind(name){\n"
            + "    var idx=(name||'').lastIndexOf('.');\n"
            + "    if(idx<0)return '';\n"
            + "    var ext=name.slice(idx+1).toLowerCase();\n"
            + "    if(ext==='jpg'||ext==='jpeg'||ext==='png'||ext==='webp'||ext==='gif'||ext==='bmp'||ext==='heic'||ext==='heif')return 'image';\n"
            + "    if(ext==='mp4'||ext==='m4v'||ext==='webm'||ext==='mov'||ext==='mkv'||ext==='3gp')return 'video';\n"
            + "    if(ext==='mp3'||ext==='m4a'||ext==='flac'||ext==='wav'||ext==='ogg'||ext==='opus'||ext==='aac')return 'audio';\n"
            + "    return '';\n"
            + "  }\n"
            + "  function mediaBadge(kind){\n"
            + "    if(kind==='image')return 'IMG';\n"
            + "    if(kind==='video')return 'VID';\n"
            + "    if(kind==='audio')return 'AUD';\n"
            + "    return '';\n"
            + "  }\n"
            + "  function stopPreviewMedia(){\n"
            + "    var body=$('previewBody');\n"
            + "    if(!body)return;\n"
            + "    var els=body.querySelectorAll('video,audio');\n"
            + "    for(var i=0;i<els.length;i++){\n"
            + "      try{els[i].pause();}catch(e){}\n"
            + "      try{els[i].removeAttribute('src');if(typeof els[i].load==='function')els[i].load();}catch(e){}\n"
            + "    }\n"
            + "  }\n"
            + "  function closePreview(){\n"
            + "    stopPreviewMedia();\n"
            + "    $('previewBody').innerHTML='';\n"
            + "    $('previewModal').classList.add('hidden');\n"
            + "    previewList=[];\n"
            + "    previewIndex=-1;\n"
            + "  }\n"
            + "  function renderPreview(){\n"
            + "    if(previewIndex<0||previewIndex>=previewList.length)return;\n"
            + "    stopPreviewMedia();\n"
            + "    var item=previewList[previewIndex];\n"
            + "    $('previewTitle').textContent=item.name;\n"
            + "    $('previewCounter').textContent=(previewIndex+1)+' / '+previewList.length;\n"
            + "    $('prevMediaBtn').disabled=(previewIndex<=0);\n"
            + "    $('nextMediaBtn').disabled=(previewIndex>=previewList.length-1);\n"
            + "    var dlUrl='/api/download?path='+encodeURIComponent(item.full);\n"
            + "    var inlineUrl=dlUrl+'&inline=1';\n"
            + "    $('previewDownloadLink').href=dlUrl;\n"
            + "    var body=$('previewBody');\n"
            + "    body.innerHTML='';\n"
            + "    if(item.kind==='image'){\n"
            + "      var img=document.createElement('img');\n"
            + "      img.className='preview-media';\n"
            + "      img.alt='';\n"
            + "      img.src=inlineUrl;\n"
            + "      body.appendChild(img);\n"
            + "    }else if(item.kind==='video'){\n"
            + "      var vid=document.createElement('video');\n"
            + "      vid.className='preview-media';\n"
            + "      vid.controls=true;\n"
            + "      vid.autoplay=true;\n"
            + "      vid.playsInline=true;\n"
            + "      vid.src=inlineUrl;\n"
            + "      body.appendChild(vid);\n"
            + "    }else if(item.kind==='audio'){\n"
            + "      var art=document.createElement('img');\n"
            + "      art.className='preview-art';\n"
            + "      art.alt='';\n"
            + "      art.src='/api/thumb?path='+encodeURIComponent(item.full)+'&s=256&v='+encodeURIComponent((item.mtime||0)+'-'+(item.size||0));\n"
            + "      art.onerror=function(){this.style.display='none';};\n"
            + "      body.appendChild(art);\n"
            + "      var aud=document.createElement('audio');\n"
            + "      aud.controls=true;\n"
            + "      aud.autoplay=true;\n"
            + "      aud.style.width='100%';\n"
            + "      aud.src=inlineUrl;\n"
            + "      body.appendChild(aud);\n"
            + "    }\n"
            + "  }\n"
            + "  function openPreview(fullPath){\n"
            + "    var items=[];\n"
            + "    for(var i=0;i<currentEntries.length;i++){\n"
            + "      if(currentEntries[i].kind)items.push(currentEntries[i]);\n"
            + "    }\n"
            + "    var found=-1;\n"
            + "    for(var j=0;j<items.length;j++){\n"
            + "      if(items[j].full===fullPath){found=j;break;}\n"
            + "    }\n"
            + "    if(found<0)return;\n"
            + "    previewList=items;\n"
            + "    previewIndex=found;\n"
            + "    $('previewModal').classList.remove('hidden');\n"
            + "    renderPreview();\n"
            + "  }\n"
            + "  function stepPreview(delta){\n"
            + "    if($('previewModal').classList.contains('hidden'))return;\n"
            + "    var next=previewIndex+delta;\n"
            + "    if(next<0||next>=previewList.length)return;\n"
            + "    previewIndex=next;\n"
            + "    renderPreview();\n"
            + "  }\n"
            + "  function showPin(){authed=false;closeClipboard();closePreview();$('pinView').classList.remove('hidden');$('appView').classList.add('hidden');$('pinInput').focus();}\n"
            + "  function showApp(){authed=true;$('pinView').classList.add('hidden');$('appView').classList.remove('hidden');}\n"
            + "  function apiFetch(url,opts){return fetch(url,opts).then(function(r){if(r.status===401){showPin();throw new Error('Unauthorized');}return r;});}\n"
            + "  function hashFor(p){\n"
            + "    if(!p)return '#';\n"
            + "    var parts=p.split('/'),out=[];\n"
            + "    for(var i=0;i<parts.length;i++){if(parts[i])out.push(encodeURIComponent(parts[i]));}\n"
            + "    return out.length?('#/'+out.join('/')):'#';\n"
            + "  }\n"
            + "  function parseHash(){\n"
            + "    var h=location.hash||'';\n"
            + "    if(h.charAt(0)==='#')h=h.slice(1);\n"
            + "    if(h.charAt(0)==='/')h=h.slice(1);\n"
            + "    if(!h)return '';\n"
            + "    var parts=h.split('/'),out=[];\n"
            + "    for(var i=0;i<parts.length;i++){\n"
            + "      if(!parts[i])continue;\n"
            + "      try{out.push(decodeURIComponent(parts[i]));}catch(e){return '';}\n"
            + "    }\n"
            + "    return out.join('/');\n"
            + "  }\n"
            + "  function updateSelBar(){\n"
            + "    var keys=Object.keys(selected);\n"
            + "    if(keys.length>0){$('selCount').textContent=keys.length+' selected';$('normalToolbar').classList.add('hidden');$('selBar').classList.remove('hidden');}\n"
            + "    else{$('selCount').textContent='0 selected';$('selBar').classList.add('hidden');$('normalToolbar').classList.remove('hidden');}\n"
            + "    var sa=$('selectAll');\n"
            + "    if(sa){var total=currentEntries.length;sa.disabled=(total===0);sa.checked=(total>0&&keys.length===total);sa.indeterminate=(keys.length>0&&keys.length<total);}\n"
            + "  }\n"
            + "  function clearSelection(){\n"
            + "    selected={};\n"
            + "    var boxes=$('fileList').querySelectorAll('.row-chk');\n"
            + "    for(var i=0;i<boxes.length;i++)boxes[i].checked=false;\n"
            + "    updateSelBar();\n"
            + "  }\n"
            + "  function renderCrumbs(p){\n"
            + "    var parts=p?p.split('/'):[];\n"
            + "    var html='<a data-path=\"\">Root</a>';\n"
            + "    var acc='';\n"
            + "    for(var i=0;i<parts.length;i++){\n"
            + "      acc=acc?(acc+'/'+parts[i]):parts[i];\n"
            + "      html+=' / <a data-path=\"'+escHtml(acc)+'\">'+escHtml(parts[i])+'</a>';\n"
            + "    }\n"
            + "    $('crumbs').innerHTML=html;\n"
            + "    var links=$('crumbs').querySelectorAll('a');\n"
            + "    for(var j=0;j<links.length;j++){links[j].onclick=function(){loadDir(this.getAttribute('data-path'),true);};}\n"
            + "  }\n"
            + "  function saveSort(){try{localStorage.setItem('epod_ft_sort',JSON.stringify({key:sortKey,dir:sortDir}));}catch(e){}}\n"
            + "  function updateSortHeaders(){\n"
            + "    var ths=document.querySelectorAll('th.sort-th');\n"
            + "    for(var i=0;i<ths.length;i++){\n"
            + "      var th=ths[i],k=th.getAttribute('data-sort'),ind=th.querySelector('.sort-ind');\n"
            + "      if(k===sortKey){th.setAttribute('aria-sort',sortDir==='asc'?'ascending':'descending');if(ind)ind.textContent=(sortDir==='asc')?'\\u25B2':'\\u25BC';}\n"
            + "      else{th.setAttribute('aria-sort','none');if(ind)ind.textContent='';}\n"
            + "    }\n"
            + "  }\n"
            + "  function cmpName(a,b){\n"
            + "    var an=(a.name||'').toLowerCase(),bn=(b.name||'').toLowerCase();\n"
            + "    if(an<bn)return -1;if(an>bn)return 1;\n"
            + "    if((a.name||'')<(b.name||''))return -1;if((a.name||'')>(b.name||''))return 1;\n"
            + "    return 0;\n"
            + "  }\n"
            + "  function sortEntries(list){\n"
            + "    var copy=list.slice(),mult=(sortDir==='asc')?1:-1;\n"
            + "    copy.sort(function(a,b){\n"
            + "      var da=!!a.dir,db=!!b.dir;\n"
            + "      if(da!==db)return da?-1:1;\n"
            + "      var c=0;\n"
            + "      if(sortKey==='size'){if(!da)c=((a.size||0)-(b.size||0))*mult;}\n"
            + "      else if(sortKey==='mtime'){c=((a.mtime||0)-(b.mtime||0))*mult;}\n"
            + "      else{c=cmpName(a,b)*mult;}\n"
            + "      return c!==0?c:cmpName(a,b);\n"
            + "    });\n"
            + "    return copy;\n"
            + "  }\n"
            + "  function setSort(key){\n"
            + "    if(sortKey===key){sortDir=(sortDir==='asc')?'desc':'asc';}\n"
            + "    else{sortKey=key;sortDir=(key==='name')?'asc':'desc';}\n"
            + "    saveSort();\n"
            + "    updateSortHeaders();\n"
            + "    if(curPath!==null)renderEntries();\n"
            + "  }\n"
            + "  function renderEntries(){\n"
            + "    currentEntries=[];\n"
            + "    var tb=$('fileList');\n"
            + "    tb.innerHTML='';\n"
            + "    if(curPath){\n"
            + "      var up=document.createElement('tr');\n"
            + "      up.className='up-row';\n"
            + "      up.innerHTML='<td class=\"chk-col\"></td><td colspan=\"4\" class=\"name-col\"><a class=\"name-link\">.. (Up)</a></td>';\n"
            + "      up.querySelector('a').onclick=function(){loadDir(curParent||'',true);};\n"
            + "      tb.appendChild(up);\n"
            + "    }\n"
            + "    var entries=sortEntries(rawEntries);\n"
            + "    if(entries.length===0){\n"
            + "      var em=document.createElement('tr');\n"
            + "      em.className='empty-row';\n"
            + "      em.innerHTML='<td colspan=\"5\">Empty folder</td>';\n"
            + "      tb.appendChild(em);\n"
            + "    }\n"
            + "    for(var i=0;i<entries.length;i++){\n"
            + "      (function(e){\n"
            + "        var full=curPath?(curPath+'/'+e.name):e.name;\n"
            + "        var kind=e.dir?'':mediaKind(e.name);\n"
            + "        currentEntries.push({full:full,name:e.name,dir:!!e.dir,size:e.size||0,mtime:e.mtime||0,kind:kind});\n"
            + "        var tr=document.createElement('tr');\n"
            + "        tr.className='entry-row';\n"
            + "        var icon=e.dir?'[DIR] ':'';\n"
            + "        var dlHref='/api/download?path='+encodeURIComponent(full);\n"
            + "        var nameCellHtml='';\n"
            + "        if(kind){\n"
            + "          var thumbSrc='/api/thumb?path='+encodeURIComponent(full)+'&s=96&v='+encodeURIComponent((e.mtime||0)+'-'+(e.size||0));\n"
            + "          nameCellHtml='<div class=\"name-cell\"><span class=\"thumb-wrap\" title=\"Preview\"><img class=\"thumb\" loading=\"lazy\" decoding=\"async\" alt=\"\" src=\"'+thumbSrc+'\"></span><a class=\"name-link\">'+escHtml(e.name)+'</a></div>';\n"
            + "        }else{\n"
            + "          nameCellHtml='<a class=\"name-link\">'+icon+escHtml(e.name)+'</a>';\n"
            + "        }\n"
            + "        tr.innerHTML='<td class=\"chk-col\"><input type=\"checkbox\" class=\"row-chk\" aria-label=\"'+escHtml('Select '+e.name)+'\"></td>'\n"
            + "          +'<td class=\"name-col\">'+nameCellHtml+'</td>'\n"
            + "          +'<td class=\"num size-col'+(e.dir?' size-empty':'')+'\">'+(e.dir?'-':fmtSize(e.size))+'</td>'\n"
            + "          +'<td class=\"num mtime-col\">'+escHtml(fmtDate(e.mtime))+'</td>'\n"
            + "          +'<td class=\"actions actions-col\">'+(e.dir?'':'<a href=\"'+dlHref+'\">Download</a>')+'<button class=\"del-btn\">Delete</button></td>';\n"
            + "        var chk=tr.querySelector('.row-chk');\n"
            + "        chk.checked=!!selected[full];\n"
            + "        chk.onchange=function(){\n"
            + "          if(this.checked){selected[full]={name:e.name,dir:!!e.dir};}\n"
            + "          else{delete selected[full];}\n"
            + "          updateSelBar();\n"
            + "        };\n"
            + "        var nameEl=tr.querySelector('.name-link');\n"
            + "        if(e.dir){nameEl.onclick=function(){loadDir(full,true);};}\n"
            + "        else if(kind){\n"
            + "          nameEl.href=dlHref;\n"
            + "          nameEl.onclick=function(ev){if(ev.metaKey||ev.ctrlKey||ev.shiftKey||ev.altKey)return;ev.preventDefault();openPreview(full);};\n"
            + "          var tw=tr.querySelector('.thumb-wrap');\n"
            + "          var tImg=tr.querySelector('.thumb');\n"
            + "          if(tImg){\n"
            + "            tImg.onerror=function(){\n"
            + "              if(this.parentNode)this.parentNode.removeChild(this);\n"
            + "              if(tw){var b=document.createElement('span');b.className='thumb-badge';b.textContent=mediaBadge(kind);tw.appendChild(b);}\n"
            + "            };\n"
            + "          }\n"
            + "          if(tw){tw.onclick=function(){openPreview(full);};}\n"
            + "        }\n"
            + "        else{nameEl.href=dlHref;}\n"
            + "        tr.querySelector('.del-btn').onclick=function(){\n"
            + "          if(!confirm('Delete \"'+e.name+'\"?'))return;\n"
            + "          apiFetch('/api/delete',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({path:full})})\n"
            + "            .then(function(r){if(!r.ok)throw new Error('Delete failed');loadDir(curPath||'',false);})\n"
            + "            .catch(function(err){setStatus(err.message);});\n"
            + "        };\n"
            + "        tb.appendChild(tr);\n"
            + "      })(entries[i]);\n"
            + "    }\n"
            + "    updateSelBar();\n"
            + "  }\n"
            + "  function loadDir(p,push){\n"
            + "    closePreview();\n"
            + "    var target=p||'';\n"
            + "    if(push&&target!==curPath){history.pushState({path:target},'',hashFor(target));}\n"
            + "    selected={};\n"
            + "    currentEntries=[];\n"
            + "    rawEntries=[];\n"
            + "    updateSelBar();\n"
            + "    setStatus('Loading...');\n"
            + "    apiFetch('/api/list?path='+encodeURIComponent(target))\n"
            + "      .then(function(r){return r.json().then(function(j){if(!r.ok)throw new Error(j.error||'Failed');return j;});})\n"
            + "      .then(function(data){\n"
            + "        curPath=data.path||'';\n"
            + "        curParent=data.parent||'';\n"
            + "        selected={};\n"
            + "        rawEntries=data.entries||[];\n"
            + "        renderCrumbs(curPath);\n"
            + "        renderEntries();\n"
            + "        setStatus(rawEntries.length+' item(s)');\n"
            + "      })\n"
            + "      .catch(function(err){setStatus(err.message);});\n"
            + "  }\n"
            + "  function uploadFiles(files){\n"
            + "    if(!files||!files.length)return;\n"
            + "    var idx=0;\n"
            + "    $('progWrap').style.display='block';\n"
            + "    function next(){\n"
            + "      if(idx>=files.length){\n"
            + "        $('progWrap').style.display='none';\n"
            + "        $('progBar').style.width='0%';\n"
            + "        setStatus('Uploaded '+files.length+' file(s)');\n"
            + "        loadDir(curPath||'',false);\n"
            + "        return;\n"
            + "      }\n"
            + "      var f=files[idx++];\n"
            + "      setStatus('Uploading '+f.name+' ('+idx+'/'+files.length+')...');\n"
            + "      var xhr=new XMLHttpRequest();\n"
            + "      xhr.open('POST','/api/upload?path='+encodeURIComponent(curPath||'')+'&name='+encodeURIComponent(f.name));\n"
            + "      xhr.upload.onprogress=function(ev){if(ev.lengthComputable){$('progBar').style.width=Math.round(ev.loaded*100/ev.total)+'%';}};\n"
            + "      xhr.onload=function(){\n"
            + "        if(xhr.status===401){showPin();return;}\n"
            + "        if(xhr.status>=200&&xhr.status<300){next();}\n"
            + "        else{setStatus('Upload failed: '+xhr.status);$('progWrap').style.display='none';}\n"
            + "      };\n"
            + "      xhr.onerror=function(){setStatus('Upload error');$('progWrap').style.display='none';};\n"
            + "      xhr.send(f);\n"
            + "    }\n"
            + "    next();\n"
            + "  }\n"
            + "  function loadText(showStatus){\n"
            + "    apiFetch('/api/text').then(function(r){return r.json().then(function(d){if(!r.ok)throw new Error(d.error||'Failed');return d;});}).then(function(d){\n"
            + "      $('textDrop').value=d.text||'';\n"
            + "      if(showStatus){setTextStatus('Loaded',true);}\n"
            + "    }).catch(function(e){setTextStatus(e.message,false);});\n"
            + "  }\n"
            + "  function initApp(){\n"
            + "    var initPath=parseHash();\n"
            + "    history.replaceState({path:initPath},'',hashFor(initPath));\n"
            + "    loadDir(initPath,false);\n"
            + "  }\n"
            + "  window.addEventListener('popstate',function(ev){\n"
            + "    if(!authed)return;\n"
            + "    var target=(ev.state&&typeof ev.state.path==='string')?ev.state.path:parseHash();\n"
            + "    loadDir(target,false);\n"
            + "  });\n"
            + "  $('pinForm').onsubmit=function(ev){\n"
            + "    ev.preventDefault();\n"
            + "    $('pinErr').textContent='';\n"
            + "    fetch('/api/auth',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({pin:$('pinInput').value})})\n"
            + "      .then(function(r){return r.json().then(function(j){return {ok:r.ok,status:r.status,body:j};});})\n"
            + "      .then(function(res){\n"
            + "        if(res.ok){$('pinInput').value='';showApp();initApp();}\n"
            + "        else{$('pinErr').textContent=res.body.error||('Error '+res.status);}\n"
            + "      }).catch(function(){$('pinErr').textContent='Connection failed';});\n"
            + "  };\n"
            + "  $('clipboardBtn').onclick=openClipboard;\n"
            + "  $('closeClipboardBtn').onclick=closeClipboard;\n"
            + "  $('clipboardModal').onclick=function(ev){if(ev.target===this)closeClipboard();};\n"
            + "  $('closePreviewBtn').onclick=closePreview;\n"
            + "  $('previewModal').onclick=function(ev){if(ev.target===this)closePreview();};\n"
            + "  $('prevMediaBtn').onclick=function(){stepPreview(-1);};\n"
            + "  $('nextMediaBtn').onclick=function(){stepPreview(1);};\n"
            + "  document.addEventListener('keydown',function(ev){\n"
            + "    if(!$('previewModal').classList.contains('hidden')){\n"
            + "      if(ev.key==='Escape'){closePreview();}\n"
            + "      else if(ev.key==='ArrowLeft'){ev.preventDefault();stepPreview(-1);}\n"
            + "      else if(ev.key==='ArrowRight'){ev.preventDefault();stepPreview(1);}\n"
            + "      return;\n"
            + "    }\n"
            + "    if(ev.key==='Escape'&&!$('clipboardModal').classList.contains('hidden'))closeClipboard();\n"
            + "  });\n"
            + "  $('uploadBtn').onclick=function(){$('fileInput').click();};\n"
            + "  $('refreshBtn').onclick=function(){loadDir(curPath||'',false);};\n"
            + "  $('mkdirBtn').onclick=function(){\n"
            + "    var name=prompt('New folder name:');\n"
            + "    if(!name)return;\n"
            + "    apiFetch('/api/mkdir',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({path:curPath||'',name:name})})\n"
            + "      .then(function(r){if(!r.ok)throw new Error('Could not create folder');loadDir(curPath||'',false);})\n"
            + "      .catch(function(e){setStatus(e.message);});\n"
            + "  };\n"
            + "  $('selectAll').onchange=function(){\n"
            + "    var checked=this.checked;\n"
            + "    selected={};\n"
            + "    var boxes=$('fileList').querySelectorAll('.row-chk');\n"
            + "    for(var i=0;i<currentEntries.length;i++){\n"
            + "      var item=currentEntries[i];\n"
            + "      if(checked){selected[item.full]={name:item.name,dir:item.dir};}\n"
            + "      if(boxes[i])boxes[i].checked=checked;\n"
            + "    }\n"
            + "    updateSelBar();\n"
            + "  };\n"
            + "  $('selClearBtn').onclick=clearSelection;\n"
            + "  $('selDownloadBtn').onclick=function(){\n"
            + "    var keys=Object.keys(selected);\n"
            + "    if(!keys.length)return;\n"
            + "    if(keys.length===1&&!selected[keys[0]].dir){\n"
            + "      var a=document.createElement('a');\n"
            + "      a.href='/api/download?path='+encodeURIComponent(keys[0]);\n"
            + "      a.style.display='none';\n"
            + "      document.body.appendChild(a);a.click();document.body.removeChild(a);\n"
            + "      return;\n"
            + "    }\n"
            + "    var form=document.createElement('form');\n"
            + "    form.method='POST';form.action='/api/download-zip';form.style.display='none';\n"
            + "    var inp=document.createElement('input');\n"
            + "    inp.type='hidden';inp.name='paths';inp.value=keys.join('\\n');\n"
            + "    form.appendChild(inp);document.body.appendChild(form);form.submit();document.body.removeChild(form);\n"
            + "  };\n"
            + "  $('selDeleteBtn').onclick=function(){\n"
            + "    var keys=Object.keys(selected);\n"
            + "    if(!keys.length)return;\n"
            + "    if(!confirm('Delete '+keys.length+' selected item(s)?'))return;\n"
            + "    var idx=0;\n"
            + "    function delNext(){\n"
            + "      if(idx>=keys.length){loadDir(curPath||'',false);return;}\n"
            + "      var p=keys[idx++];\n"
            + "      setStatus('Deleting ('+idx+'/'+keys.length+')...');\n"
            + "      $('selCount').textContent='Deleting ('+idx+'/'+keys.length+')...';\n"
            + "      apiFetch('/api/delete',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({path:p})})\n"
            + "        .then(function(r){if(!r.ok)throw new Error('Delete failed');delNext();})\n"
            + "        .catch(function(err){setStatus(err.message);loadDir(curPath||'',false);});\n"
            + "    }\n"
            + "    delNext();\n"
            + "  };\n"
            + "  $('fileInput').onchange=function(){uploadFiles(this.files);this.value='';};\n"
            + "  document.body.ondragover=function(ev){if(authed){ev.preventDefault();}};\n"
            + "  document.body.ondrop=function(ev){if(authed&&ev.dataTransfer&&ev.dataTransfer.files&&ev.dataTransfer.files.length){ev.preventDefault();uploadFiles(ev.dataTransfer.files);}};\n"
            + "  $('sendTextBtn').onclick=function(){\n"
            + "    apiFetch('/api/text',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({text:$('textDrop').value})})\n"
            + "      .then(function(r){if(!r.ok)throw new Error('Failed ('+r.status+')');setTextStatus('Sent to device',true);})\n"
            + "      .catch(function(e){setTextStatus(e.message,false);});\n"
            + "  };\n"
            + "  $('loadTextBtn').onclick=function(){loadText(true);};\n"
            + "  $('copyTextBtn').onclick=function(){\n"
            + "    var txt=$('textDrop').value;\n"
            + "    function fallbackCopy(){\n"
            + "      $('textDrop').select();\n"
            + "      try{document.execCommand('copy');setTextStatus('Copied',true);}\n"
            + "      catch(e){setTextStatus('Copy failed',false);}\n"
            + "    }\n"
            + "    if(navigator.clipboard&&navigator.clipboard.writeText){navigator.clipboard.writeText(txt).then(function(){setTextStatus('Copied',true);},fallbackCopy);}\n"
            + "    else{fallbackCopy();}\n"
            + "  };\n"
            + "  var sortHeaders=document.querySelectorAll('th.sort-th');\n"
            + "  for(var si=0;si<sortHeaders.length;si++){\n"
            + "    (function(th){\n"
            + "      th.onclick=function(){setSort(th.getAttribute('data-sort'));};\n"
            + "      th.onkeydown=function(ev){if(ev.key==='Enter'||ev.key===' '){ev.preventDefault();setSort(th.getAttribute('data-sort'));}};\n"
            + "    })(sortHeaders[si]);\n"
            + "  }\n"
            + "  updateSortHeaders();\n"
            + "  if(authed){initApp();}\n"
            + "})();\n"
            + "</script>\n"
            + "</body>\n"
            + "</html>\n";
    }

    // ==================== Internal Types ====================

    static final class ChunkedOutputStream extends OutputStream {
        private final OutputStream out;
        private final byte[] oneByte = new byte[1];
        private boolean finished = false;

        ChunkedOutputStream(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            oneByte[0] = (byte) b;
            write(oneByte, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (finished) {
                throw new IOException("Chunked stream already finished");
            }
            if (len <= 0) {
                return;
            }
            byte[] head = (Integer.toHexString(len) + "\r\n").getBytes(StandardCharsets.ISO_8859_1);
            out.write(head);
            out.write(b, off, len);
            out.write('\r');
            out.write('\n');
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        void finish() throws IOException {
            if (!finished) {
                finished = true;
                out.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            }
        }

        @Override
        public void close() throws IOException {
            out.flush();
        }
    }

    private static final class HttpRequest {
        final String method;
        final String path;
        final Map<String, String> queryParams;
        final Map<String, String> headers;

        HttpRequest(String method, String path, Map<String, String> queryParams, Map<String, String> headers) {
            this.method = method;
            this.path = path;
            this.queryParams = queryParams;
            this.headers = headers;
        }
    }

    private static final class HttpStatusException extends Exception {
        final int status;
        final String reason;

        HttpStatusException(int status, String reason, String message) {
            super(message);
            this.status = status;
            this.reason = reason;
        }
    }
}
