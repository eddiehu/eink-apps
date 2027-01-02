package com.epod.utilities;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Pure Java 11 zero-dependency tests for WirelessAdbPolicy.
 */
public final class WirelessAdbPolicyTest {
    private static int passed = 0;

    public static void main(String[] args) {
        testTailscaleIpv4Range();
        testClatIpv4Range();
        testUsableLanIpv4();
        testMatchesLocalHostIpv4AndIpv6();
        testSelectDisplayIpPriority();
        testFilterNonClatIpv4();
        testFormatEndpointAndCopyable();
        testResolveSlotWatchdogLifecycle();
        System.out.println("ALL " + passed + " WIRELESS ADB POLICY TESTS PASSED");
    }

    private static byte[] ip4(int a, int b, int c, int d) {
        return new byte[]{(byte) a, (byte) b, (byte) c, (byte) d};
    }

    private static byte[] ip6(int... ints) {
        byte[] out = new byte[16];
        for (int i = 0; i < 16 && i < ints.length; i++) {
            out[i] = (byte) ints[i];
        }
        return out;
    }

    private static WirelessAdbPolicy.InterfaceAddressInfo info(
            String iface, byte[] addr, String host, boolean loopback, boolean linkLocal, boolean up) {
        return new WirelessAdbPolicy.InterfaceAddressInfo(iface, addr, host, loopback, linkLocal, up);
    }

    private static void testTailscaleIpv4Range() {
        assertTrue(WirelessAdbPolicy.isTailscaleIpv4(ip4(100, 64, 0, 1)), "100.64.0.1 is Tailscale CGNAT");
        assertTrue(WirelessAdbPolicy.isTailscaleIpv4(ip4(100, 100, 42, 7)), "100.100.42.7 is Tailscale CGNAT");
        assertTrue(WirelessAdbPolicy.isTailscaleIpv4(ip4(100, 127, 255, 254)), "100.127.255.254 is Tailscale CGNAT");

        assertTrue(!WirelessAdbPolicy.isTailscaleIpv4(ip4(100, 63, 255, 255)), "100.63.255.255 below 100.64/10");
        assertTrue(!WirelessAdbPolicy.isTailscaleIpv4(ip4(100, 128, 0, 0)), "100.128.0.0 above 100.64/10");
        assertTrue(!WirelessAdbPolicy.isTailscaleIpv4(ip4(192, 168, 1, 10)), "192.168.1.10 is not Tailscale");
        assertTrue(!WirelessAdbPolicy.isTailscaleIpv4(null), "null not Tailscale");
        assertTrue(!WirelessAdbPolicy.isTailscaleIpv4(ip6(0xfd, 0x7a)), "IPv6 not Tailscale IPv4");
    }

    private static void testClatIpv4Range() {
        assertTrue(WirelessAdbPolicy.isClatIpv4(ip4(192, 0, 0, 0)), "192.0.0.0 is CLAT");
        assertTrue(WirelessAdbPolicy.isClatIpv4(ip4(192, 0, 0, 4)), "192.0.0.4 is CLAT");
        assertTrue(WirelessAdbPolicy.isClatIpv4(ip4(192, 0, 0, 7)), "192.0.0.7 is CLAT");

        assertTrue(!WirelessAdbPolicy.isClatIpv4(ip4(192, 0, 0, 8)), "192.0.0.8 outside 192.0.0.0/29");
        assertTrue(!WirelessAdbPolicy.isClatIpv4(ip4(192, 168, 1, 4)), "192.168.1.4 not CLAT");
        assertTrue(!WirelessAdbPolicy.isClatIpv4(null), "null not CLAT");
        assertTrue(!WirelessAdbPolicy.isClatIpv4(new byte[]{1, 2, 3}), "short array not CLAT");
    }

    private static void testUsableLanIpv4() {
        assertTrue(WirelessAdbPolicy.isUsableLanIpv4(ip4(192, 168, 1, 55)), "192.168.1.55 usable LAN");
        assertTrue(WirelessAdbPolicy.isUsableLanIpv4(ip4(10, 0, 0, 42)), "10.0.0.42 usable LAN");
        assertTrue(WirelessAdbPolicy.isUsableLanIpv4(ip4(172, 16, 5, 10)), "172.16.5.10 usable LAN");
        assertTrue(WirelessAdbPolicy.isUsableLanIpv4(ip4(192, 0, 0, 8)), "192.0.0.8 non-CLAT usable");

        assertTrue(!WirelessAdbPolicy.isUsableLanIpv4(ip4(127, 0, 0, 1)), "loopback rejected");
        assertTrue(!WirelessAdbPolicy.isUsableLanIpv4(ip4(0, 0, 0, 0)), "0.0.0.0 rejected");
        assertTrue(!WirelessAdbPolicy.isUsableLanIpv4(ip4(169, 254, 12, 34)), "link-local rejected");
        assertTrue(!WirelessAdbPolicy.isUsableLanIpv4(ip4(224, 0, 0, 251)), "multicast 224/4 rejected");
        assertTrue(!WirelessAdbPolicy.isUsableLanIpv4(ip4(239, 255, 255, 250)), "multicast 239/8 rejected");
        assertTrue(!WirelessAdbPolicy.isUsableLanIpv4(ip4(192, 0, 0, 4)), "CLAT rejected from LAN");
        assertTrue(!WirelessAdbPolicy.isUsableLanIpv4(ip4(100, 80, 1, 2)), "Tailscale CGNAT rejected from LAN");
        assertTrue(!WirelessAdbPolicy.isUsableLanIpv4(ip6(0xfe, 0x80)), "IPv6 rejected from LAN IPv4");
        assertTrue(!WirelessAdbPolicy.isUsableLanIpv4(null), "null rejected");
    }

    private static void testMatchesLocalHostIpv4AndIpv6() {
        byte[] localV4 = ip4(192, 168, 1, 50);
        byte[] localTs = ip4(100, 90, 10, 20);
        byte[] localV6 = ip6(0xfe, 0x80, 0, 0, 0, 0, 0, 0, 0x12, 0x34, 0x56, 0x78, 0x9a, 0xbc, 0xde, 0xf0);
        List<byte[]> localAddrs = Arrays.asList(localV4, localTs, localV6);

        assertTrue(WirelessAdbPolicy.matchesLocalHost(ip4(192, 168, 1, 50), localAddrs),
                "matches local IPv4");
        assertTrue(WirelessAdbPolicy.matchesLocalHost(ip4(100, 90, 10, 20), localAddrs),
                "matches local Tailscale IPv4");
        assertTrue(WirelessAdbPolicy.matchesLocalHost(
                ip6(0xfe, 0x80, 0, 0, 0, 0, 0, 0, 0x12, 0x34, 0x56, 0x78, 0x9a, 0xbc, 0xde, 0xf0),
                localAddrs),
                "matches local IPv6");

        assertTrue(WirelessAdbPolicy.matchesLocalHost(ip4(127, 0, 0, 1), localAddrs),
                "matches IPv4 loopback even when omitted from localAddrs");
        assertTrue(WirelessAdbPolicy.matchesLocalHost(ip4(127, 0, 1, 1), Collections.emptyList()),
                "matches 127.0.0.0/8 loopback with empty locals");
        assertTrue(WirelessAdbPolicy.matchesLocalHost(
                ip6(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
                Collections.emptyList()),
                "matches IPv6 loopback ::1");
        assertTrue(!WirelessAdbPolicy.isLoopbackBytes(ip4(128, 0, 0, 1)), "128.0.0.1 is not loopback");
        assertTrue(!WirelessAdbPolicy.isLoopbackBytes(ip4(100, 78, 49, 72)), "Tailscale IP is not loopback");
        assertTrue(!WirelessAdbPolicy.isLoopbackBytes(
                ip6(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2)), "::2 is not loopback");
        assertTrue(!WirelessAdbPolicy.isLoopbackBytes(null), "null is not loopback");

        assertTrue(!WirelessAdbPolicy.matchesLocalHost(ip4(192, 168, 1, 51), localAddrs),
                "rejects foreign IPv4 on shared Wi-Fi");
        assertTrue(!WirelessAdbPolicy.matchesLocalHost(
                ip6(0xfe, 0x80, 0, 0, 0, 0, 0, 0, 0x12, 0x34, 0x56, 0x78, 0x9a, 0xbc, 0xde, 0xf1),
                localAddrs),
                "rejects foreign IPv6 on shared Wi-Fi");
        assertTrue(!WirelessAdbPolicy.matchesLocalHost(null, localAddrs), "rejects null candidate");
        assertTrue(!WirelessAdbPolicy.matchesLocalHost(localV4, Collections.emptyList()), "rejects empty locals");
    }

    private static void testSelectDisplayIpPriority() {
        WirelessAdbPolicy.InterfaceAddressInfo clat = info(
                "v4-rmnet0", ip4(192, 0, 0, 4), "192.0.0.4", false, false, true);
        WirelessAdbPolicy.InterfaceAddressInfo ethLan = info(
                "eth0", ip4(10, 0, 0, 15), "10.0.0.15", false, false, true);
        WirelessAdbPolicy.InterfaceAddressInfo wlanLan = info(
                "wlan0", ip4(192, 168, 1, 77), "192.168.1.77", false, false, true);
        WirelessAdbPolicy.InterfaceAddressInfo cgnatCell = info(
                "rmnet0", ip4(100, 70, 0, 9), "100.70.0.9", false, false, true);
        WirelessAdbPolicy.InterfaceAddressInfo cgnatCcmni = info(
                "ccmni0", ip4(100, 80, 1, 2), "100.80.1.2", false, false, true);
        WirelessAdbPolicy.InterfaceAddressInfo tunTs = info(
                "tun0", ip4(100, 101, 22, 33), "100.101.22.33", false, false, true);
        WirelessAdbPolicy.InterfaceAddressInfo tailscaleIface = info(
                "tailscale0", ip4(100, 102, 33, 44), "100.102.33.44", false, false, true);
        WirelessAdbPolicy.InterfaceAddressInfo downTun = info(
                "tun1", ip4(100, 102, 1, 1), "100.102.1.1", false, false, false);

        List<WirelessAdbPolicy.InterfaceAddressInfo> all = Arrays.asList(
                clat, ethLan, wlanLan, cgnatCell, cgnatCcmni, tunTs, downTun);

        // Tailscale active: prefers tun* Tailscale IPv4 over non-tun CGNAT and LAN
        assertEquals("100.101.22.33",
                WirelessAdbPolicy.selectDisplayIp(all, "192.168.1.77", true),
                "tailscaleActive prefers tun* Tailscale IP");

        // Tailscale active: also accepts tailscale* interface prefix
        assertEquals("100.102.33.44",
                WirelessAdbPolicy.selectDisplayIp(
                        Arrays.asList(clat, cgnatCell, wlanLan, tailscaleIface),
                        "192.168.1.77", true),
                "tailscaleActive accepts tailscale* interface IP");

        // Tailscale inactive: prefers wlan* LAN IPv4 over eth0 and Tailscale
        assertEquals("192.168.1.77",
                WirelessAdbPolicy.selectDisplayIp(all, "10.0.0.15", false),
                "tailscale inactive prefers wlan* LAN IP");

        // Tailscale active but no tun/tailscale up -> ignores rmnet0/ccmni0 CGNAT and falls back to wlan* LAN IP
        assertEquals("192.168.1.77",
                WirelessAdbPolicy.selectDisplayIp(
                        Arrays.asList(clat, cgnatCell, cgnatCcmni, ethLan, wlanLan, downTun),
                        null, true),
                "tailscaleActive without tun ignores rmnet/ccmni CGNAT and falls back to LAN");

        // Tailscale active with ONLY rmnet0/ccmni0 CGNAT up -> returns null (never cellular CGNAT)
        assertEquals(null,
                WirelessAdbPolicy.selectDisplayIp(
                        Arrays.asList(clat, cgnatCell, cgnatCcmni, downTun),
                        null, true),
                "tailscaleActive with only rmnet/ccmni CGNAT returns null");

        // Non-wlan LAN fallback when wlan0 absent
        assertEquals("10.0.0.15",
                WirelessAdbPolicy.selectDisplayIp(Arrays.asList(clat, ethLan), null, false),
                "falls back to eth0 LAN when wlan missing");

        // Resolved host IP fallback when interfaces empty; CLAT/loopback/link-local resolved IP rejected
        assertEquals("192.168.1.88",
                WirelessAdbPolicy.selectDisplayIp(Collections.singletonList(clat), "192.168.1.88", false),
                "falls back to non-CLAT resolvedHostIp");
        assertEquals(null,
                WirelessAdbPolicy.selectDisplayIp(Collections.singletonList(clat), "192.0.0.4", false),
                "rejects CLAT resolvedHostIp");
        assertEquals(null,
                WirelessAdbPolicy.selectDisplayIp(Collections.singletonList(clat), "127.0.0.1", false),
                "rejects loopback resolvedHostIp");

        // When tailscaleActive=false and no LAN or resolvedHostIp:
        // - cellular rmnet0/ccmni0 CGNAT is NEVER returned
        assertEquals(null,
                WirelessAdbPolicy.selectDisplayIp(
                        Arrays.asList(clat, cgnatCell, cgnatCcmni), "fe80::1", false),
                "tailscale inactive never falls back to rmnet/ccmni CGNAT");
        // - valid tun* Tailscale IP is returned as last fallback
        assertEquals("100.101.22.33",
                WirelessAdbPolicy.selectDisplayIp(Arrays.asList(clat, cgnatCell, tunTs), "fe80::1", false),
                "tailscale inactive falls back to tun Tailscale IP if no LAN or IPv4 resolvedHostIp");
    }

    private static void testFilterNonClatIpv4() {
        assertEquals("192.168.1.88", WirelessAdbPolicy.filterNonClatIpv4("192.168.1.88"), "accepts LAN IPv4");
        assertEquals("100.101.22.33", WirelessAdbPolicy.filterNonClatIpv4("100.101.22.33"), "accepts Tailscale IPv4");
        assertEquals(null, WirelessAdbPolicy.filterNonClatIpv4("127.0.0.1"), "rejects loopback");
        assertEquals(null, WirelessAdbPolicy.filterNonClatIpv4("0.0.0.0"), "rejects unspecified 0.0.0.0");
        assertEquals(null, WirelessAdbPolicy.filterNonClatIpv4("169.254.10.20"), "rejects link-local");
        assertEquals(null, WirelessAdbPolicy.filterNonClatIpv4("224.0.0.251"), "rejects multicast");
        assertEquals(null, WirelessAdbPolicy.filterNonClatIpv4("192.0.0.4"), "rejects CLAT");
        assertEquals(null, WirelessAdbPolicy.filterNonClatIpv4("fe80::1"), "rejects IPv6");
    }

    private static void testFormatEndpointAndCopyable() {
        assertEquals("Connect Wi-Fi",
                WirelessAdbPolicy.formatEndpoint("192.168.1.50", 37455, false),
                "disconnected Wi-Fi shows Connect Wi-Fi");
        assertEquals("192.168.1.50:37455",
                WirelessAdbPolicy.formatEndpoint("192.168.1.50", 37455, true),
                "ip and port formatted");
        assertEquals("100.101.22.33:\u2026",
                WirelessAdbPolicy.formatEndpoint("100.101.22.33", 0, true),
                "ip without port formatted with ellipsis");
        assertEquals(":37455",
                WirelessAdbPolicy.formatEndpoint(null, 37455, true),
                "port without ip formatted");
        assertEquals("Resolving\u2026",
                WirelessAdbPolicy.formatEndpoint(null, 0, true),
                "missing ip and port shows Resolving");

        assertTrue(WirelessAdbPolicy.isCopyableEndpoint("192.168.1.50", 37455), "valid endpoint copyable");
        assertTrue(!WirelessAdbPolicy.isCopyableEndpoint("192.168.1.50", 0), "port 0 not copyable");
        assertTrue(!WirelessAdbPolicy.isCopyableEndpoint("", 37455), "empty ip not copyable");
        assertTrue(!WirelessAdbPolicy.isCopyableEndpoint(null, 37455), "null ip not copyable");
    }

    private static void testResolveSlotWatchdogLifecycle() {
        assertEquals(10_000L, WirelessAdbPolicy.RESOLVE_WATCHDOG_TIMEOUT_MS, "watchdog timeout is 10s");

        WirelessAdbPolicy.ResolveSlotState slot = new WirelessAdbPolicy.ResolveSlotState();
        assertTrue(slot.isIdle(), "starts idle");
        assertEquals(0L, slot.inFlightToken(), "initial token is 0");

        // Normal begin -> complete flow; late watchdog for same token is ignored
        long t1 = slot.beginResolve();
        assertTrue(!slot.isIdle(), "slot busy during resolve");
        assertEquals(1L, t1, "first token is 1");
        assertTrue(slot.completeResolve(t1), "matching complete succeeds");
        assertTrue(slot.isIdle(), "idle after complete");
        assertTrue(!slot.onWatchdogTimeout(t1), "watchdog after complete is ignored");

        // Dropped callback -> watchdog unwedges slot; late callback for old token cannot clobber next resolve
        long t2 = slot.beginResolve();
        assertEquals(2L, t2, "tokens are strictly monotonic");
        assertTrue(!slot.completeResolve(t1), "stale complete ignored while t2 active");
        assertTrue(!slot.onWatchdogTimeout(t1), "stale watchdog ignored while t2 active");
        assertTrue(slot.onWatchdogTimeout(t2), "matching watchdog unwedges t2");
        assertTrue(slot.isIdle(), "idle after watchdog timeout");

        // Next resolve begins cleanly after watchdog reset; late callback for t2 is rejected
        long t3 = slot.beginResolve();
        assertEquals(3L, t3, "third token is 3");
        assertTrue(!slot.completeResolve(t2), "late t2 callback ignored while t3 in flight");
        assertTrue(!slot.onWatchdogTimeout(t2), "duplicate t2 watchdog ignored while t3 in flight");
        assertEquals(t3, slot.inFlightToken(), "t3 remains active");
        assertTrue(slot.completeResolve(t3), "t3 completes cleanly");
        assertTrue(slot.isIdle(), "idle after t3 complete");
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Assertion failed: " + msg);
        }
        passed++;
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("Assertion failed (" + msg + "): expected=" + expected + " actual=" + actual);
        }
        passed++;
    }
}
