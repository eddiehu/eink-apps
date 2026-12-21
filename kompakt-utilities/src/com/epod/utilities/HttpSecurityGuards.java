package com.epod.utilities;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Locale;

/**
 * Canonical path-traversal, filename sanitization, Host/Origin CSRF, and IPv4/IPv6 DNS-rebinding guards
 * for {@link FileTransferServer}. Pure Java 11 zero-dep.
 */
final class HttpSecurityGuards {

    private final File rootDir;
    private final String rootCanonical;
    private final String rootPrefix;

    HttpSecurityGuards(File rootDir, String rootCanonical, String rootPrefix) {
        this.rootDir = rootDir;
        this.rootCanonical = rootCanonical;
        this.rootPrefix = rootPrefix;
    }

    // ==================== Path Security & File Helpers ====================

    File resolveSafePath(String rawRelPath, boolean forbidRoot) throws HttpCodecAndJson.HttpStatusException {
        return resolveSafePath(rawRelPath, forbidRoot, false);
    }

    File resolveSafePath(String rawRelPath, boolean forbidRoot, boolean allowFinalSymlink)
            throws HttpCodecAndJson.HttpStatusException {
        if (rawRelPath == null || rawRelPath.isEmpty()) {
            if (forbidRoot) {
                throw new HttpCodecAndJson.HttpStatusException(403, "Forbidden", "Root path not allowed");
            }
            return rootDir;
        }
        if (rawRelPath.indexOf('\0') >= 0 || rawRelPath.indexOf('\\') >= 0) {
            throw new HttpCodecAndJson.HttpStatusException(403, "Forbidden", "Invalid path");
        }
        String normalized = rawRelPath;
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        if (normalized.isEmpty()) {
            if (forbidRoot) {
                throw new HttpCodecAndJson.HttpStatusException(403, "Forbidden", "Root path not allowed");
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
                throw new HttpCodecAndJson.HttpStatusException(403, "Forbidden", "Path traversal denied");
            }
            current = new File(current, seg);
        }
        if (forbidRoot && current.equals(rootDir)) {
            throw new HttpCodecAndJson.HttpStatusException(403, "Forbidden", "Root path not allowed");
        }
        if (allowFinalSymlink && Files.isSymbolicLink(current.toPath())) {
            File parent = current.getParentFile();
            if (parent == null) {
                throw new HttpCodecAndJson.HttpStatusException(403, "Forbidden", "Invalid path");
            }
            verifyInsideRoot(parent);
            return current;
        }
        verifyInsideRoot(current);
        if (forbidRoot) {
            try {
                if (current.getCanonicalPath().equals(rootCanonical)) {
                    throw new HttpCodecAndJson.HttpStatusException(403, "Forbidden", "Root path not allowed");
                }
            } catch (IOException e) {
                throw new HttpCodecAndJson.HttpStatusException(403, "Forbidden", "Invalid path");
            }
        }
        return current;
    }

    void verifyInsideRoot(File target) throws HttpCodecAndJson.HttpStatusException {
        try {
            String canon = target.getCanonicalPath();
            if (!canon.equals(rootCanonical) && !canon.startsWith(rootPrefix)) {
                throw new HttpCodecAndJson.HttpStatusException(403, "Forbidden", "Path outside root");
            }
        } catch (IOException e) {
            throw new HttpCodecAndJson.HttpStatusException(403, "Forbidden", "Path validation failed");
        }
    }

    boolean isInsideRootCanonical(String canon) {
        return canon.equals(rootCanonical) || canon.startsWith(rootPrefix);
    }

    String toRelativePath(File file) throws IOException {
        String canon = file.getCanonicalPath();
        if (canon.equals(rootCanonical)) {
            return "";
        }
        if (canon.startsWith(rootPrefix)) {
            return canon.substring(rootPrefix.length()).replace(File.separatorChar, '/');
        }
        return "";
    }

    static String computeParentPath(String relPath) {
        if (relPath == null || relPath.isEmpty()) {
            return "";
        }
        int slash = relPath.lastIndexOf('/');
        return (slash < 0) ? "" : relPath.substring(0, slash);
    }

    static String sanitizeFilename(String rawName) throws HttpCodecAndJson.HttpStatusException {
        if (rawName == null) {
            throw new HttpCodecAndJson.HttpStatusException(400, "Bad Request", "Missing filename");
        }
        String name = rawName.trim();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            throw new HttpCodecAndJson.HttpStatusException(400, "Bad Request", "Invalid filename");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || c == '\0' || c < 0x20) {
                throw new HttpCodecAndJson.HttpStatusException(400, "Bad Request", "Invalid characters in filename");
            }
        }
        if (name.contains("..")) {
            throw new HttpCodecAndJson.HttpStatusException(400, "Bad Request", "Invalid filename");
        }
        return name;
    }

    static File pickNonCollidingFile(File dir, String name) {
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

    // ==================== Host / Origin CSRF & DNS Rebinding Guards ====================

    static boolean isAllowedHostHeader(String rawHost, int expectedPort) {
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

    static boolean isAllowedPostOrigin(HttpCodecAndJson.HttpRequest req, String rawHost, int expectedPort) {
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
}
