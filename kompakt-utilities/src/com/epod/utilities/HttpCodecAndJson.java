package com.epod.utilities;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Raw HTTP/1.1 I/O, chunked transfer streaming, JSON/form parsing, and MIME/Content-Disposition helpers
 * for {@link FileTransferServer}. Pure Java 11 zero-dep.
 */
final class HttpCodecAndJson {

    static final int STREAM_BUFFER_SIZE = 64 * 1024;
    static final int MAX_HEADER_BYTES = 16 * 1024;

    private HttpCodecAndJson() {}

    static final class HttpRequest {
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

    static final class HttpStatusException extends Exception {
        final int status;
        final String reason;

        HttpStatusException(int status, String reason, String message) {
            super(message);
            this.status = status;
            this.reason = reason;
        }
    }

    static class ChunkedOutputStream extends OutputStream {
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

    // ==================== HTTP I/O ====================

    static HttpRequest readRequestHead(Socket socket, BufferedInputStream in, int maxHeaderWaitMs)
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

    static byte[] readBoundedBody(HttpRequest req, BufferedInputStream in, int maxBytes)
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

    static long streamFixedTo(InputStream in, OutputStream out, long length)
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

    static long streamChunkedTo(BufferedInputStream in, OutputStream out, int maxBytes)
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

    static String readLineCrlf(InputStream in) throws IOException {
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

    static boolean isChunkedTransfer(String te) {
        return te != null && te.toLowerCase(Locale.US).contains("chunked");
    }

    static void sendJsonOk(OutputStream out, String json, Map<String, String> extraHeaders) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json; charset=utf-8");
        headers.put("Cache-Control", "no-store");
        if (extraHeaders != null) {
            headers.putAll(extraHeaders);
        }
        sendResponse(out, 200, "OK", headers, json.getBytes(StandardCharsets.UTF_8));
    }

    static void sendJsonError(OutputStream out, int status, String reason, String message, boolean isApi)
            throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json; charset=utf-8");
        if (isApi) {
            headers.put("Cache-Control", "no-store");
        }
        String body = "{\"error\":" + jsonString(message != null ? message : reason) + "}";
        sendResponse(out, status, reason, headers, body.getBytes(StandardCharsets.UTF_8));
    }

    static void sendResponse(OutputStream out, int status, String reason, Map<String, String> headers, byte[] body)
            throws IOException {
        headers.put("Content-Length", String.valueOf(body.length));
        writeResponseHead(out, status, reason, headers);
        if (body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    static void writeResponseHead(OutputStream out, int status, String reason, Map<String, String> headers)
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

    static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ==================== Parsing & Escaping ====================

    static Map<String, String> parseQueryString(String query) throws HttpStatusException {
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

    static String urlDecodeStrict(String s) throws HttpStatusException {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            throw new HttpStatusException(400, "Bad Request", "Malformed URL encoding");
        }
    }

    static Map<String, String> parseJsonOrForm(String contentType, byte[] body) throws HttpStatusException {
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

    static List<String> parsePathsFromBody(String contentType, byte[] body) throws HttpStatusException {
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
    static Map<String, String> parseFlatJsonObject(String json) throws HttpStatusException {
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

    static String buildContentDisposition(String filename) {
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

    static String guessContentType(String name) {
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

    static boolean isSafeInlineMediaType(String contentType) {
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

    static boolean isThumbnailCandidate(String name) {
        return !getMediaKind(name).isEmpty();
    }
}
