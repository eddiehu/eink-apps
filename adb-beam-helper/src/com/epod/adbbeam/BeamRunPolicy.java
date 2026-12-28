package com.epod.adbbeam;

import com.epod.utilities.AdbBeamPolicy;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure Java 11 policy for Tasker-triggered and manual Wireless ADB beaming on standard Android devices.
 */
public final class BeamRunPolicy {
    public static final String ACTION_BEAM_NOW = "com.epod.adbbeam.ACTION_BEAM_NOW";
    public static final String ACTION_CONFIGURE_ADB_BEAM = "com.epod.adbbeam.ACTION_CONFIGURE_ADB_BEAM";
    public static final String TRIGGER_RECEIVER_CLASS = "com.epod.adbbeam.BeamTriggerReceiver";
    public static final String PACKAGE_NAME = "com.epod.adbbeam";

    public static final long DEFAULT_DEDUP_COOLDOWN_MS = 15_000L;
    public static final int MAX_DELAY_MS = 3_000;

    private BeamRunPolicy() {}

    public enum Precondition {
        READY("Ready"),
        NO_TARGETS("No targets configured"),
        ADB_OFF("Wireless ADB is off"),
        WIFI_OFF("Wi-Fi is disconnected"),
        TAILSCALE_OFF("Tailscale VPN is inactive"),
        NO_TAILSCALE_IP("No Tailscale IPv4 address");

        public final String message;

        Precondition(String message) {
            this.message = message;
        }
    }

    public static Precondition evaluatePreconditions(
            boolean hasTargets,
            boolean tailscaleVpnActive,
            String tailscaleIp,
            boolean adbEnabled,
            boolean wifiConnected) {
        if (!hasTargets) {
            return Precondition.NO_TARGETS;
        }
        if (!adbEnabled) {
            return Precondition.ADB_OFF;
        }
        if (!wifiConnected) {
            return Precondition.WIFI_OFF;
        }
        if (!tailscaleVpnActive) {
            return Precondition.TAILSCALE_OFF;
        }
        if (AdbBeamPolicy.parseTailscaleIpv4Bytes(tailscaleIp) == null) {
            return Precondition.NO_TAILSCALE_IP;
        }
        return Precondition.READY;
    }

    public static boolean shouldSkipRecentBeam(
            boolean force,
            String endpoint,
            String lastSuccessEndpoint,
            long lastSuccessMs,
            long nowMs,
            long cooldownMs) {
        if (force || cooldownMs <= 0L) {
            return false;
        }
        if (endpoint == null || endpoint.isEmpty() || !endpoint.equals(lastSuccessEndpoint)) {
            return false;
        }
        if (lastSuccessMs <= 0L || nowMs < lastSuccessMs) {
            return false;
        }
        return (nowMs - lastSuccessMs) < cooldownMs;
    }

    public static int clampDelayMs(int rawDelayMs) {
        if (rawDelayMs <= 0) {
            return 0;
        }
        return Math.min(rawDelayMs, MAX_DELAY_MS);
    }

    public static String formatRelativeAge(long timestampMs, long nowMs) {
        if (timestampMs <= 0L) {
            return "Never";
        }
        long diffMs = Math.max(0L, nowMs - timestampMs);
        long sec = diffMs / 1000L;
        if (sec < 5L) {
            return "Just now";
        }
        if (sec < 60L) {
            return sec + "s ago";
        }
        long min = sec / 60L;
        if (min < 60L) {
            return min + "m ago";
        }
        long hr = min / 60L;
        if (hr < 24L) {
            return hr + "h ago";
        }
        return (hr / 24L) + "d ago";
    }

    public static String serializeTargetStatuses(Map<String, String> statuses) {
        if (statuses == null || statuses.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : statuses.entrySet()) {
            String host = sanitizeField(entry.getKey());
            String status = sanitizeField(entry.getValue());
            if (!host.isEmpty()) {
                sb.append(host).append('\t').append(status).append('\n');
            }
        }
        return sb.toString();
    }

    public static Map<String, String> parseTargetStatuses(String raw) {
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> out = new LinkedHashMap<>();
        String[] lines = raw.split("\n", -1);
        for (String line : lines) {
            if (line.isEmpty()) {
                continue;
            }
            int tab = line.indexOf('\t');
            if (tab <= 0) {
                continue;
            }
            String host = line.substring(0, tab).trim();
            String status = line.substring(tab + 1).trim();
            if (!host.isEmpty()) {
                out.put(host, status);
            }
        }
        return out;
    }

    public static String buildTaskerIntentSummary() {
        return "Action: " + ACTION_BEAM_NOW + "\n"
                + "Package: " + PACKAGE_NAME + "\n"
                + "Class: " + TRIGGER_RECEIVER_CLASS + "\n"
                + "Target: Broadcast Receiver\n"
                + "Optional Extra: delay_ms:1500";
    }

    private static String sanitizeField(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\t' || c == '\n' || c == '\r' || c < 0x20 || c == 0x7F) {
                continue;
            }
            sb.append(c);
        }
        return sb.toString().trim();
    }
}
