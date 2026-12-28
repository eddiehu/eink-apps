package com.epod.adbbeam;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure-JVM unit tests for BeamRunPolicy.
 */
public final class BeamRunPolicyTest {
    private static int passed = 0;

    private static void assertTrue(String name, boolean cond) {
        if (!cond) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
    }

    private static void assertEq(String name, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAILED: " + name + " expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    public static void main(String[] args) {
        testPreconditions();
        testDedupCooldown();
        testDelayClamping();
        testRelativeAgeFormatting();
        testTargetStatusRoundTrip();
        testTaskerIntentSummary();
        System.out.println("BeamRunPolicyTest: " + passed + " assertions passed.");
    }

    private static void testPreconditions() {
        assertEq("no targets", BeamRunPolicy.Precondition.NO_TARGETS,
                BeamRunPolicy.evaluatePreconditions(false, true, "100.101.103.65", true, true));
        assertEq("adb off", BeamRunPolicy.Precondition.ADB_OFF,
                BeamRunPolicy.evaluatePreconditions(true, true, "100.101.103.65", false, true));
        assertEq("wifi off", BeamRunPolicy.Precondition.WIFI_OFF,
                BeamRunPolicy.evaluatePreconditions(true, true, "100.101.103.65", true, false));
        assertEq("tailscale vpn off", BeamRunPolicy.Precondition.TAILSCALE_OFF,
                BeamRunPolicy.evaluatePreconditions(true, false, "100.101.103.65", true, true));
        assertEq("non-tailscale vpn ip", BeamRunPolicy.Precondition.NO_TAILSCALE_IP,
                BeamRunPolicy.evaluatePreconditions(true, true, "192.168.1.50", true, true));
        assertEq("null tailscale ip", BeamRunPolicy.Precondition.NO_TAILSCALE_IP,
                BeamRunPolicy.evaluatePreconditions(true, true, null, true, true));
        assertEq("ready", BeamRunPolicy.Precondition.READY,
                BeamRunPolicy.evaluatePreconditions(true, true, "100.101.103.65", true, true));
    }

    private static void testDedupCooldown() {
        long t0 = 1_700_000_000_000L;
        assertTrue("skip duplicate inside cooldown",
                BeamRunPolicy.shouldSkipRecentBeam(false, "100.101.103.65:41234", "100.101.103.65:41234", t0, t0 + 5_000L, 15_000L));
        assertTrue("force bypasses cooldown",
                !BeamRunPolicy.shouldSkipRecentBeam(true, "100.101.103.65:41234", "100.101.103.65:41234", t0, t0 + 5_000L, 15_000L));
        assertTrue("different port does not skip",
                !BeamRunPolicy.shouldSkipRecentBeam(false, "100.101.103.65:41235", "100.101.103.65:41234", t0, t0 + 5_000L, 15_000L));
        assertTrue("expired cooldown does not skip",
                !BeamRunPolicy.shouldSkipRecentBeam(false, "100.101.103.65:41234", "100.101.103.65:41234", t0, t0 + 15_000L, 15_000L));
        assertTrue("clock rollback does not skip",
                !BeamRunPolicy.shouldSkipRecentBeam(false, "100.101.103.65:41234", "100.101.103.65:41234", t0, t0 - 1_000L, 15_000L));
    }

    private static void testDelayClamping() {
        assertEq("negative delay", 0, BeamRunPolicy.clampDelayMs(-500));
        assertEq("zero delay", 0, BeamRunPolicy.clampDelayMs(0));
        assertEq("normal delay", 1500, BeamRunPolicy.clampDelayMs(1500));
        assertEq("clamped max delay", BeamRunPolicy.MAX_DELAY_MS, BeamRunPolicy.clampDelayMs(99_999));
    }

    private static void testRelativeAgeFormatting() {
        long now = 1_700_000_100_000L;
        assertEq("never", "Never", BeamRunPolicy.formatRelativeAge(0L, now));
        assertEq("just now", "Just now", BeamRunPolicy.formatRelativeAge(now - 2_000L, now));
        assertEq("seconds", "30s ago", BeamRunPolicy.formatRelativeAge(now - 30_000L, now));
        assertEq("minutes", "5m ago", BeamRunPolicy.formatRelativeAge(now - 300_000L, now));
        assertEq("hours", "3h ago", BeamRunPolicy.formatRelativeAge(now - 3 * 3600_000L, now));
        assertEq("days", "2d ago", BeamRunPolicy.formatRelativeAge(now - 2 * 86_400_000L, now));
    }

    private static void testTargetStatusRoundTrip() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("100.109.161.82", "Connected");
        map.put("100.75.31.1", "Offline\nInjected\tTab");
        String serialized = BeamRunPolicy.serializeTargetStatuses(map);
        Map<String, String> parsed = BeamRunPolicy.parseTargetStatuses(serialized);
        assertEq("size", 2, parsed.size());
        assertEq("host1", "Connected", parsed.get("100.109.161.82"));
        assertEq("host2 sanitized", "OfflineInjectedTab", parsed.get("100.75.31.1"));
    }

    private static void testTaskerIntentSummary() {
        String summary = BeamRunPolicy.buildTaskerIntentSummary();
        assertTrue("contains action", summary.contains(BeamRunPolicy.ACTION_BEAM_NOW));
        assertTrue("contains package", summary.contains(BeamRunPolicy.PACKAGE_NAME));
        assertTrue("contains receiver class", summary.contains(BeamRunPolicy.TRIGGER_RECEIVER_CLASS));
    }
}
