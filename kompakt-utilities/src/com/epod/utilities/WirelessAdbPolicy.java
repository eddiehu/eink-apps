package com.epod.utilities;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Pure Java 11 policy for Wireless ADB host verification, Tailscale/LAN IP selection, and endpoint formatting.
 */
public final class WirelessAdbPolicy {
    public static final long RESOLVE_WATCHDOG_TIMEOUT_MS = 10_000L;

    private WirelessAdbPolicy() {}

    /**
     * Pure Java 11 state tracker for Android 12's single-slot NSD resolve lifecycle and watchdog
     * timeout. Prevents concurrent resolves, ignores stale callbacks/timeouts, and allows a
     * watchdog timeout to unwedge a dropped platform callback without overlapping a newer resolve.
     */
    public static final class ResolveSlotState {
        private long nextTokenSeq = 0L;
        private long inFlightToken = 0L;

        public boolean isIdle() {
            return inFlightToken == 0L;
        }

        public long inFlightToken() {
            return inFlightToken;
        }

        public long beginResolve() {
            if (inFlightToken != 0L) {
                throw new IllegalStateException("Resolve already in flight: " + inFlightToken);
            }
            long token = ++nextTokenSeq;
            inFlightToken = token;
            return token;
        }

        public boolean completeResolve(long token) {
            if (token == 0L || token != inFlightToken) {
                return false;
            }
            inFlightToken = 0L;
            return true;
        }

        public boolean onWatchdogTimeout(long token) {
            if (token == 0L || token != inFlightToken) {
                return false;
            }
            inFlightToken = 0L;
            return true;
        }
    }

    public static final class InterfaceAddressInfo {
        public final String ifaceName;
        public final byte[] addrBytes;
        public final String hostAddress;
        public final boolean loopback;
        public final boolean linkLocal;
        public final boolean up;

        public InterfaceAddressInfo(
                String ifaceName,
                byte[] addrBytes,
                String hostAddress,
                boolean loopback,
                boolean linkLocal,
                boolean up) {
            this.ifaceName = ifaceName;
            this.addrBytes = addrBytes != null ? addrBytes.clone() : null;
            this.hostAddress = hostAddress;
            this.loopback = loopback;
            this.linkLocal = linkLocal;
            this.up = up;
        }
    }

    /**
     * Returns true if {@code addr} is an IPv4 address in Tailscale's CGNAT range {@code 100.64.0.0/10}.
     */
    public static boolean isTailscaleIpv4(byte[] addr) {
        if (addr == null || addr.length != 4) {
            return false;
        }
        int b0 = addr[0] & 0xFF;
        int b1 = addr[1] & 0xFF;
        return b0 == 100 && (b1 & 0xC0) == 0x40;
    }

    /**
     * Returns true if {@code addr} is an IPv4 address in RFC 7335 CLAT range {@code 192.0.0.0/29}.
     */
    public static boolean isClatIpv4(byte[] addr) {
        if (addr == null || addr.length != 4) {
            return false;
        }
        int b0 = addr[0] & 0xFF;
        int b1 = addr[1] & 0xFF;
        int b2 = addr[2] & 0xFF;
        int b3 = addr[3] & 0xFF;
        return b0 == 192 && b1 == 0 && b2 == 0 && (b3 & 0xF8) == 0;
    }

    /**
     * Returns true if {@code addr} is a usable non-loopback, non-link-local, non-multicast,
     * non-CLAT, non-Tailscale IPv4 address.
     */
    public static boolean isUsableLanIpv4(byte[] addr) {
        if (addr == null || addr.length != 4) {
            return false;
        }
        int b0 = addr[0] & 0xFF;
        int b1 = addr[1] & 0xFF;
        // 0.0.0.0/8 (unspecified / "this network") and 127.0.0.0/8 (loopback)
        if (b0 == 0 || b0 == 127) {
            return false;
        }
        // 169.254.0.0/16 (link-local)
        if (b0 == 169 && b1 == 254) {
            return false;
        }
        // 224.0.0.0/4 (multicast)
        if ((b0 & 0xF0) == 0xE0) {
            return false;
        }
        if (isClatIpv4(addr) || isTailscaleIpv4(addr)) {
            return false;
        }
        return true;
    }

    /**
     * Returns true if {@code addr} is IPv4 loopback ({@code 127.0.0.0/8}) or IPv6 loopback ({@code ::1}).
     */
    public static boolean isLoopbackBytes(byte[] addr) {
        if (addr == null) {
            return false;
        }
        if (addr.length == 4) {
            return (addr[0] & 0xFF) == 127;
        }
        if (addr.length == 16) {
            for (int i = 0; i < 15; i++) {
                if (addr[i] != 0) {
                    return false;
                }
            }
            return addr[15] == 1;
        }
        return false;
    }

    /**
     * Exact byte comparison for IPv4 (4 bytes) or IPv6 (16 bytes) against this device's local addresses.
     * Loopback addresses ({@code 127.0.0.0/8}, {@code ::1}) always refer to this device and match directly.
     */
    public static boolean matchesLocalHost(byte[] candidateAddr, List<byte[]> localAddrs) {
        if (candidateAddr == null) {
            return false;
        }
        if (isLoopbackBytes(candidateAddr)) {
            return true;
        }
        if (localAddrs == null || localAddrs.isEmpty()) {
            return false;
        }
        for (byte[] local : localAddrs) {
            if (local != null && Arrays.equals(candidateAddr, local)) {
                return true;
            }
        }
        return false;
    }

    public static String selectDisplayIp(
            List<InterfaceAddressInfo> interfaces,
            String resolvedHostIp,
            boolean tailscaleActive) {
        String tailscaleIp = findTailscaleIp(interfaces);
        String lanIp = findLanIp(interfaces);
        String resolvedIpv4 = filterNonClatIpv4(resolvedHostIp);

        if (tailscaleActive) {
            if (tailscaleIp != null) return tailscaleIp;
            if (lanIp != null) return lanIp;
            return resolvedIpv4;
        }
        if (lanIp != null) return lanIp;
        if (resolvedIpv4 != null) return resolvedIpv4;
        return tailscaleIp;
    }

    static String formatEndpoint(String ip, int port, boolean wifiConnected) {
        if (!wifiConnected) {
            return "Connect Wi-Fi";
        }
        boolean hasIp = ip != null && !ip.isEmpty();
        if (hasIp && port > 0) {
            return ip + ":" + port;
        }
        if (hasIp) {
            return ip + ":\u2026";
        }
        if (port > 0) {
            return ":" + port;
        }
        return "Resolving\u2026";
    }

    static boolean isCopyableEndpoint(String ip, int port) {
        return ip != null && !ip.isEmpty() && port > 0;
    }

    public static String findTailscaleIp(List<InterfaceAddressInfo> interfaces) {
        if (interfaces == null) {
            return null;
        }
        for (InterfaceAddressInfo info : interfaces) {
            if (!isEligibleInfo(info) || !isTailscaleIpv4(info.addrBytes)) {
                continue;
            }
            if (startsWithIgnoreCase(info.ifaceName, "tun")
                    || startsWithIgnoreCase(info.ifaceName, "tailscale")) {
                return info.hostAddress;
            }
        }
        return null;
    }

    private static String findLanIp(List<InterfaceAddressInfo> interfaces) {
        if (interfaces == null) {
            return null;
        }
        String fallback = null;
        for (InterfaceAddressInfo info : interfaces) {
            if (!isEligibleInfo(info) || !isUsableLanIpv4(info.addrBytes)) {
                continue;
            }
            if (startsWithIgnoreCase(info.ifaceName, "wlan")) {
                return info.hostAddress;
            }
            if (fallback == null) {
                fallback = info.hostAddress;
            }
        }
        return fallback;
    }

    private static boolean isEligibleInfo(InterfaceAddressInfo info) {
        return info != null
                && info.up
                && !info.loopback
                && !info.linkLocal
                && info.addrBytes != null
                && info.hostAddress != null
                && !info.hostAddress.isEmpty();
    }

    private static boolean startsWithIgnoreCase(String value, String prefix) {
        return value != null && value.toLowerCase(Locale.US).startsWith(prefix);
    }

    static String filterNonClatIpv4(String ip) {
        byte[] bytes = parseIpv4Bytes(ip);
        if (bytes == null || (!isUsableLanIpv4(bytes) && !isTailscaleIpv4(bytes))) {
            return null;
        }
        return ip.trim();
    }

    private static byte[] parseIpv4Bytes(String ip) {
        if (ip == null) {
            return null;
        }
        String trimmed = ip.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String[] parts = trimmed.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) {
                return null;
            }
            int val = 0;
            for (int j = 0; j < p.length(); j++) {
                char c = p.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                val = val * 10 + (c - '0');
            }
            if (val > 255) {
                return null;
            }
            out[i] = (byte) val;
        }
        return out;
    }
}
