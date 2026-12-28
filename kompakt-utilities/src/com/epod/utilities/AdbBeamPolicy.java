package com.epod.utilities;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure Java 11 security and protocol policy for Wireless ADB endpoint beaming over Tailscale.
 */
public final class AdbBeamPolicy {
    public static final int DEFAULT_PORT = 18765;
    public static final String ENDPOINT_PATH = "/v1/adb-endpoint";
    public static final int MIN_PORT = 1024;
    public static final int MAX_PORT = 65535;
    public static final int MIN_TOKEN_LEN = 32;
    public static final int MAX_TOKEN_LEN = 128;
    public static final int MAX_TARGETS = 4;
    public static final int MAX_LABEL_LEN = 24;

    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    private AdbBeamPolicy() {}

    /**
     * Immutable Tailscale ADB beam receiver target (host, port, per-host shared secret, optional label).
     */
    public static final class Target {
        public final String label;
        public final String host;
        public final int port;
        public final String token;

        public Target(String label, String host, int port, String token) {
            this.label = sanitizeLabel(label);
            this.host = host != null ? host.trim() : "";
            this.port = port;
            this.token = token != null ? token : "";
        }

        public boolean isValid() {
            return isConfigured(host, port, token);
        }

        public String displayName() {
            return !label.isEmpty() ? label : host;
        }

        public String hostPort() {
            return host + ":" + port;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Target)) return false;
            Target other = (Target) o;
            return port == other.port
                    && label.equals(other.label)
                    && host.equals(other.host)
                    && token.equals(other.token);
        }

        @Override
        public int hashCode() {
            return Objects.hash(label, host, port, token);
        }
    }

    /**
     * Sanitizes an optional human-readable target label (strips control chars and TSV delimiters).
     */
    public static String sanitizeLabel(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_LABEL_LEN));
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '\t' || c == '\n' || c == '\r' || c == '|') {
                continue;
            }
            sb.append(c);
        }
        String trimmed = sb.toString().trim();
        if (trimmed.length() > MAX_LABEL_LEN) {
            return trimmed.substring(0, MAX_LABEL_LEN).trim();
        }
        return trimmed;
    }

    /**
     * Serializes up to {@link #MAX_TARGETS} valid unique-host targets into line-delimited TSV.
     */
    public static String serializeTargets(List<Target> targets) {
        if (targets == null || targets.isEmpty()) {
            return "";
        }
        Map<String, Target> unique = new LinkedHashMap<>();
        for (Target t : targets) {
            if (t == null || !t.isValid()) {
                continue;
            }
            if (!unique.containsKey(t.host) && unique.size() < MAX_TARGETS) {
                unique.put(t.host, t);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Target t : unique.values()) {
            sb.append(t.host)
                    .append('\t')
                    .append(t.port)
                    .append('\t')
                    .append(t.token)
                    .append('\t')
                    .append(t.label)
                    .append('\n');
        }
        return sb.toString();
    }

    /**
     * Parses serialized TSV targets, discarding malformed entries and enforcing unique hosts / {@link #MAX_TARGETS}.
     */
    public static List<Target> parseTargets(String serialized) {
        List<Target> out = new ArrayList<>();
        if (serialized == null || serialized.isEmpty()) {
            return out;
        }
        Map<String, Target> unique = new LinkedHashMap<>();
        String[] lines = serialized.split("\n", -1);
        for (String rawLine : lines) {
            String line = rawLine;
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split("\t", 4);
            if (parts.length < 3) {
                continue;
            }
            int port;
            try {
                port = Integer.parseInt(parts[1].trim());
            } catch (NumberFormatException e) {
                continue;
            }
            String label = parts.length >= 4 ? parts[3] : "";
            Target target = new Target(label, parts[0], port, parts[2]);
            if (!target.isValid()) {
                continue;
            }
            if (!unique.containsKey(target.host) && unique.size() < MAX_TARGETS) {
                unique.put(target.host, target);
            }
        }
        out.addAll(unique.values());
        return out;
    }

    /**
     * Adds or updates a target keyed by canonical Tailscale host IP.
     * Preserves an existing label when {@code incoming.label} is blank.
     * Returns {@code null} if {@code incoming} is invalid or if adding would exceed {@link #MAX_TARGETS}.
     */
    public static List<Target> upsertTarget(List<Target> existing, Target incoming) {
        if (incoming == null || !incoming.isValid()) {
            return null;
        }
        List<Target> out = sanitizeList(existing);
        for (int i = 0; i < out.size(); i++) {
            Target cur = out.get(i);
            if (cur.host.equals(incoming.host)) {
                String mergedLabel = incoming.label.isEmpty() ? cur.label : incoming.label;
                out.set(i, new Target(mergedLabel, incoming.host, incoming.port, incoming.token));
                return out;
            }
        }
        if (out.size() >= MAX_TARGETS) {
            return null;
        }
        out.add(incoming);
        return out;
    }

    /**
     * Replaces an existing target identified by {@code previousHost} with {@code incoming},
     * allowing a user to change a target's IP address or clear its label in place without leaving duplicates.
     */
    public static List<Target> replaceTarget(List<Target> existing, String previousHost, Target incoming) {
        if (incoming == null || !incoming.isValid()) {
            return null;
        }
        if (previousHost == null || previousHost.isEmpty()) {
            return upsertTarget(existing, incoming);
        }
        List<Target> base = sanitizeList(existing);
        List<Target> out = new ArrayList<>(base.size());
        boolean replaced = false;
        for (Target cur : base) {
            if (cur.host.equals(previousHost)) {
                if (!replaced) {
                    out.add(incoming);
                    replaced = true;
                }
            } else if (!cur.host.equals(incoming.host)) {
                out.add(cur);
            }
        }
        if (!replaced) {
            if (out.size() >= MAX_TARGETS) {
                return null;
            }
            out.add(incoming);
        }
        return out;
    }

    public static List<Target> removeTargetByHost(List<Target> existing, String host) {
        List<Target> out = new ArrayList<>();
        if (existing == null || existing.isEmpty()) {
            return out;
        }
        String needle = host != null ? host.trim() : "";
        for (Target t : sanitizeList(existing)) {
            if (!t.host.equals(needle)) {
                out.add(t);
            }
        }
        return out;
    }

    public static boolean hasValidTargets(List<Target> targets) {
        if (targets == null || targets.isEmpty()) {
            return false;
        }
        for (Target t : targets) {
            if (t != null && t.isValid()) {
                return true;
            }
        }
        return false;
    }

    private static List<Target> sanitizeList(List<Target> existing) {
        List<Target> out = new ArrayList<>();
        if (existing == null || existing.isEmpty()) {
            return out;
        }
        Map<String, Target> unique = new LinkedHashMap<>();
        for (Target t : existing) {
            if (t != null && t.isValid() && !unique.containsKey(t.host) && unique.size() < MAX_TARGETS) {
                unique.put(t.host, t);
            }
        }
        out.addAll(unique.values());
        return out;
    }

    /**
     * Parses a strict canonical dotted-quad IPv4 address in Tailscale's CGNAT range
     * {@code 100.64.0.0/10}. Rejects leading zeros, whitespace, brackets, ports, and non-Tailscale IPs.
     */
    public static byte[] parseTailscaleIpv4Bytes(String host) {
        if (host == null || host.isEmpty() || host.length() > 15) {
            return null;
        }
        byte[] out = new byte[4];
        int octetIndex = 0;
        int start = 0;
        int len = host.length();

        for (int i = 0; i <= len; i++) {
            boolean atEnd = (i == len);
            if (!atEnd && host.charAt(i) != '.') {
                continue;
            }
            if (octetIndex >= 4) {
                return null;
            }
            int partLen = i - start;
            if (partLen < 1 || partLen > 3) {
                return null;
            }
            if (partLen > 1 && host.charAt(start) == '0') {
                return null;
            }
            int val = 0;
            for (int j = start; j < i; j++) {
                char c = host.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                val = val * 10 + (c - '0');
            }
            if (val > 255) {
                return null;
            }
            out[octetIndex++] = (byte) val;
            start = i + 1;
        }

        if (octetIndex != 4) {
            return null;
        }
        return WirelessAdbPolicy.isTailscaleIpv4(out) ? out : null;
    }

    public static boolean isValidTargetHost(String host) {
        return parseTailscaleIpv4Bytes(host) != null;
    }

    public static boolean isValidTargetPort(int port) {
        return port >= MIN_PORT && port <= MAX_PORT;
    }

    public static boolean isValidAdbPort(int port) {
        return port >= 1 && port <= MAX_PORT;
    }

    public static boolean isValidToken(String token) {
        if (token == null) {
            return false;
        }
        int len = token.length();
        if (len < MIN_TOKEN_LEN || len > MAX_TOKEN_LEN) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            char c = token.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '_'
                    || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    public static boolean isConfigured(String host, int port, String token) {
        return isValidTargetHost(host) && isValidTargetPort(port) && isValidToken(token);
    }

    public static boolean isBeamableEndpoint(String displayIp, int port, boolean tailscaleActive) {
        return tailscaleActive && parseTailscaleIpv4Bytes(displayIp) != null && isValidAdbPort(port);
    }

    public static boolean isValidEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isEmpty()) {
            return false;
        }
        int colon = endpoint.indexOf(':');
        if (colon <= 0 || colon != endpoint.lastIndexOf(':') || colon == endpoint.length() - 1) {
            return false;
        }
        String ipPart = endpoint.substring(0, colon);
        if (parseTailscaleIpv4Bytes(ipPart) == null) {
            return false;
        }
        String portPart = endpoint.substring(colon + 1);
        if (portPart.isEmpty() || portPart.length() > 5 || portPart.charAt(0) == '0') {
            return false;
        }
        int port = 0;
        for (int i = 0; i < portPart.length(); i++) {
            char c = portPart.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
            port = port * 10 + (c - '0');
        }
        return isValidAdbPort(port);
    }

    public static String buildPayloadJson(String endpoint) {
        if (!isValidEndpoint(endpoint)) {
            throw new IllegalArgumentException("Invalid Tailscale ADB endpoint");
        }
        return "{\"endpoint\":\"" + endpoint + "\"}";
    }

    public static String computeSignatureHex(String token, long epochSec, String nonceHex, String body) {
        if (!isValidToken(token)) {
            throw new IllegalArgumentException("Invalid beam token");
        }
        if (nonceHex == null || nonceHex.isEmpty()) {
            throw new IllegalArgumentException("Invalid nonce");
        }
        if (body == null) {
            throw new IllegalArgumentException("Body must not be null");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String message = epochSec + "\n" + nonceHex + "\n" + body;
            byte[] digest = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return toLowerHex(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    public static String maskToken(String token) {
        if (!isValidToken(token)) {
            return "Not set";
        }
        return "\u2022\u2022\u2022\u2022" + token.substring(token.length() - 4);
    }

    public static boolean shouldAutoBeam(
            boolean autoEnabled,
            boolean configured,
            boolean tailscaleActive,
            boolean adbEnabled,
            boolean wifiConnected,
            String displayIp,
            int port,
            String lastAttemptedEndpoint) {
        if (!autoEnabled || !configured || !adbEnabled || !wifiConnected) {
            return false;
        }
        if (!isBeamableEndpoint(displayIp, port, tailscaleActive)) {
            return false;
        }
        String endpoint = displayIp + ":" + port;
        return !endpoint.equals(lastAttemptedEndpoint);
    }

    static String toLowerHex(byte[] bytes) {
        char[] chars = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            chars[i * 2] = HEX_CHARS[v >>> 4];
            chars[i * 2 + 1] = HEX_CHARS[v & 0x0F];
        }
        return new String(chars);
    }

    static boolean isValidNonceHex(String nonceHex) {
        if (nonceHex == null) {
            return false;
        }
        int len = nonceHex.length();
        if (len < 16 || len > 64) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            char c = nonceHex.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                return false;
            }
        }
        return true;
    }
}
