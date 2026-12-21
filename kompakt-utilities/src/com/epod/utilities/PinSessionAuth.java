package com.epod.utilities;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Constant-time PIN verification, per-IP sliding-window rate limiting, and session cookie store
 * for {@link FileTransferServer}. Pure Java 11 zero-dep.
 */
final class PinSessionAuth {

    private static final int MAX_FAILED_AUTH_ATTEMPTS = 5;
    private static final long AUTH_WINDOW_MS = 60_000L;
    private static final int MAX_TRACKED_IPS = 256;
    private static final int MAX_SESSIONS = 64;
    private static final String SESSION_COOKIE_NAME = "epod_ft_session";

    private final SecureRandom secureRandom;

    // Active session tokens (guarded by sessions)
    private final LinkedHashSet<String> sessions = new LinkedHashSet<>();

    // Per-IP failed auth timestamps (guarded by authFailures)
    private final LinkedHashMap<String, List<Long>> authFailures = new LinkedHashMap<>();

    private volatile String pin;

    PinSessionAuth(String pinOrNull, SecureRandom secureRandom) {
        this.pin = normalizePin(pinOrNull);
        this.secureRandom = secureRandom;
    }

    String getPin() {
        return pin;
    }

    void setPin(String pinOrNull) {
        String normalized = normalizePin(pinOrNull);
        this.pin = normalized;
        synchronized (sessions) {
            sessions.clear();
        }
        synchronized (authFailures) {
            authFailures.clear();
        }
    }

    boolean isPinEnabled() {
        String currentPin = this.pin;
        return currentPin != null && !currentPin.isEmpty();
    }

    boolean isAuthenticated(HttpCodecAndJson.HttpRequest req) {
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

    void handleAuth(
            HttpCodecAndJson.HttpRequest req,
            BufferedInputStream in,
            OutputStream out,
            String clientIp,
            int maxSmallBodyBytes) throws IOException {
        byte[] body;
        try {
            body = HttpCodecAndJson.readBoundedBody(req, in, maxSmallBodyBytes);
        } catch (HttpCodecAndJson.HttpStatusException e) {
            HttpCodecAndJson.sendJsonError(out, e.status, e.reason, e.getMessage(), true);
            return;
        }

        String currentPin = this.pin;
        if (currentPin == null || currentPin.isEmpty()) {
            HttpCodecAndJson.sendJsonOk(out, "{\"ok\":true}", null);
            return;
        }

        Map<String, String> params;
        try {
            params = HttpCodecAndJson.parseJsonOrForm(req.headers.get("content-type"), body);
        } catch (HttpCodecAndJson.HttpStatusException e) {
            HttpCodecAndJson.sendJsonError(out, e.status, e.reason, e.getMessage(), true);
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
                    HttpCodecAndJson.sendJsonOk(out, "{\"ok\":true}", null);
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
            HttpCodecAndJson.sendResponse(out, 429, "Too Many Requests", headers, err);
            return;
        }

        if (!valid) {
            HttpCodecAndJson.sendJsonError(out, 403, "Forbidden", "Invalid PIN", true);
            return;
        }

        String token = createSessionToken();
        Map<String, String> extraHeaders = new LinkedHashMap<>();
        extraHeaders.put("Set-Cookie", SESSION_COOKIE_NAME + "=" + token + "; HttpOnly; SameSite=Strict; Path=/");
        HttpCodecAndJson.sendJsonOk(out, "{\"ok\":true}", extraHeaders);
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

    private static String normalizePin(String pinOrNull) {
        if (pinOrNull == null) {
            return null;
        }
        String trimmed = pinOrNull.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
