package com.epod.utilities;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Pure Java 11 zero-dependency unit test suite for NotificationLogStore.
 */
public final class NotificationLogStoreTest {
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        testRingBufferCapAndOrder();
        testPersistenceRoundTripAndEscaping();
        testCorruptLinesSkippedOnLoad();
        testSmartDedupAndAlertPreservation();
        testClassifyAlertEdgeCases();
        testFilteringClearTruncationAndFormatting();
        System.out.println("ALL " + passed + " NOTIFICATION LOG STORE TESTS PASSED");
    }

    private static void testRingBufferCapAndOrder() {
        NotificationLogStore store = new NotificationLogStore(null);
        for (int i = 0; i < 125; i++) {
            store.record(new NotificationLogStore.Entry(
                    1000L + i * 10_000L,
                    "com.example.app" + i,
                    "App " + i,
                    "Title " + i,
                    "Body " + i,
                    "ch_" + i,
                    "Channel " + i,
                    "key_" + i,
                    3,
                    i % 2 == 0,
                    false,
                    false,
                    1));
        }

        assertEquals(NotificationLogStore.MAX_ENTRIES, store.getTotalCount(), "ring buffer capped at 100");
        List<NotificationLogStore.Entry> all = store.getEntries(false);
        assertEquals(100, all.size(), "getEntries(false) returns 100");
        assertEquals("Title 124", all.get(0).title, "newest entry is first");
        assertEquals("Title 25", all.get(99).title, "oldest retained entry is #25");
        assertEquals(50, store.getAlertingCount(), "alerting count among retained 100 entries");
    }

    private static void testPersistenceRoundTripAndEscaping() throws Exception {
        Path tempDir = Files.createTempDirectory("notif-log-roundtrip-");
        File logFile = new File(tempDir.toFile(), "sub/notification_log.tsv");

        NotificationLogStore store = new NotificationLogStore(logFile);
        NotificationLogStore.Entry special = new NotificationLogStore.Entry(
                1_700_000_123_456L,
                "com.example.chat",
                "Chat App",
                "Line1\tTabbed\nNewline\\Slash\rCR",
                "Emoji 🔔 & unicode café — line2\nline3\tcol2\\end",
                "ch_msg",
                "Messages\\Primary",
                "0|com.example.chat|42|null|1001",
                4,
                true,
                true,
                false,
                3);
        NotificationLogStore.Entry empties = new NotificationLogStore.Entry(
                1_700_000_000_000L,
                "com.example.silent",
                "",
                "",
                "",
                "",
                "",
                "",
                NotificationLogStore.IMPORTANCE_UNKNOWN,
                false,
                false,
                true,
                1);

        store.record(empties);
        store.record(special);
        store.save();

        assertTrue(logFile.isFile(), "log file exists after save");
        assertTrue(!new File(logFile.getPath() + ".tmp").exists(), "temp file cleaned up after atomic move");

        NotificationLogStore reloaded = new NotificationLogStore(logFile);
        reloaded.load();
        assertEquals(2, reloaded.getTotalCount(), "reloaded entry count");

        List<NotificationLogStore.Entry> entries = reloaded.getEntries(false);
        NotificationLogStore.Entry e0 = entries.get(0);
        assertEquals(special.timestampMs, e0.timestampMs, "timestamp round-trip");
        assertEquals(special.packageName, e0.packageName, "packageName round-trip");
        assertEquals(special.appLabel, e0.appLabel, "appLabel round-trip");
        assertEquals(special.title, e0.title, "title special chars round-trip");
        assertEquals(special.text, e0.text, "text unicode & special chars round-trip");
        assertEquals(special.channelId, e0.channelId, "channelId round-trip");
        assertEquals(special.channelName, e0.channelName, "channelName round-trip");
        assertEquals(special.notifKey, e0.notifKey, "notifKey round-trip");
        assertEquals(4, e0.importance, "importance round-trip");
        assertTrue(e0.alerted, "alerted round-trip");
        assertTrue(e0.audibleConfirmed, "audibleConfirmed round-trip");
        assertTrue(!e0.ongoing, "ongoing=false round-trip");
        assertEquals(3, e0.repeatCount, "repeatCount round-trip");

        NotificationLogStore.Entry e1 = entries.get(1);
        assertEquals("", e1.title, "empty title round-trip");
        assertEquals("", e1.text, "empty text round-trip");
        assertEquals(NotificationLogStore.IMPORTANCE_UNKNOWN, e1.importance, "unknown importance round-trip");
        assertTrue(e1.ongoing, "ongoing=true round-trip");
    }

    private static void testCorruptLinesSkippedOnLoad() throws Exception {
        Path tempDir = Files.createTempDirectory("notif-log-corrupt-");
        File logFile = new File(tempDir.toFile(), "notification_log.tsv");

        String content = ""
                + "\n"
                + "2\t1700000000000\tcom.bad.version\tBad\tT\tX\tc\tC\tk\t3\t1\t0\t0\t1\n"
                + "1\tnot-a-long\tcom.bad.ts\tBad\tT\tX\tc\tC\tk\t3\t1\t0\t0\t1\n"
                + "1\t1700000000000\ttoo-few-columns\n"
                + "1\t1700000001000\tcom.good.app\tGood\tHello\tWorld\tch1\tMain\tk1\t4\t1\t1\t0\t2\n"
                + "1\t1700000000500\tcom.bad.imp\tBad\tT\tX\tc\tC\tk\tnot-int\t1\t0\t0\t1\n"
                + "1\t1700000000000\tcom.good.two\tGood2\tHi\tThere\tch2\tSub\tk2\t2\t0\t0\t1\t0\n";
        Files.write(logFile.toPath(), content.getBytes(StandardCharsets.UTF_8));

        NotificationLogStore store = new NotificationLogStore(logFile);
        store.load();
        assertEquals(2, store.getTotalCount(), "only 2 valid lines loaded, corrupt skipped");
        List<NotificationLogStore.Entry> entries = store.getEntries(false);
        assertEquals("com.good.app", entries.get(0).packageName, "first valid line");
        assertEquals(2, entries.get(0).repeatCount, "first valid line repeatCount");
        assertEquals("com.good.two", entries.get(1).packageName, "second valid line");
        assertEquals(1, entries.get(1).repeatCount, "repeatCount < 1 clamped to 1");
    }

    private static void testSmartDedupAndAlertPreservation() {
        NotificationLogStore store = new NotificationLogStore(null);
        long base = 1_700_000_000_000L;

        // 1. Rapid identical non-ongoing notifications within 5s merge into repeatCount=2
        store.record(new NotificationLogStore.Entry(
                base, "com.app", "App", "New msg", "Hi", "ch", "Chat", "k_msg", 3, true, false, false, 1));
        store.record(new NotificationLogStore.Entry(
                base + 2_000L, "com.app", "App", "New msg", "Hi", "ch", "Chat", "k_msg", 3, true, false, false, 1));
        assertEquals(1, store.getTotalCount(), "rapid identical same-key merged");
        assertEquals(2, store.getEntries(false).get(0).repeatCount, "repeatCount incremented to 2");
        assertEquals(base + 2_000L, store.getEntries(false).get(0).timestampMs, "timestamp updated");

        // 2. Same key outside 5s window does NOT merge when not ongoing-silent
        store.record(new NotificationLogStore.Entry(
                base + 8_500L, "com.app", "App", "New msg", "Hi", "ch", "Chat", "k_msg", 3, true, false, false, 1));
        assertEquals(2, store.getTotalCount(), "outside 5s window adds new entry");

        // 3. Never drop an alerting/audible event when merging with silent (or vice versa)
        store.record(new NotificationLogStore.Entry(
                base + 9_000L, "com.app", "App", "New msg", "Hi", "ch", "Chat", "k_msg", 3, true, true, false, 1));
        assertEquals(3, store.getTotalCount(), "audibleConfirmed=true must not merge into audibleConfirmed=false");

        store.record(new NotificationLogStore.Entry(
                base + 9_500L, "com.app", "App", "New msg", "Hi", "ch", "Chat", "k_msg", 3, false, false, false, 1));
        assertEquals(4, store.getTotalCount(), "silent update must not overwrite alerted entry");

        // 4. Ongoing silent updates merge even beyond 5s
        store.record(new NotificationLogStore.Entry(
                base + 10_000L, "com.dl", "Downloader", "Downloading", "50%", "dl", "DL", "k_dl", 2, false, false, true, 1));
        store.record(new NotificationLogStore.Entry(
                base + 45_000L, "com.dl", "Downloader", "Downloading", "50%", "dl", "DL", "k_dl", 2, false, false, true, 1));
        assertEquals(5, store.getTotalCount(), "ongoing silent updates beyond 5s merge");
        assertEquals(2, store.getEntries(false).get(0).repeatCount, "ongoing repeatCount=2");

        // 5. Empty notifKey never dedups
        store.record(new NotificationLogStore.Entry(
                base + 46_000L, "com.nokey", "NoKey", "T", "X", "c", "C", "", 2, false, false, false, 1));
        store.record(new NotificationLogStore.Entry(
                base + 46_500L, "com.nokey", "NoKey", "T", "X", "c", "C", "", 2, false, false, false, 1));
        assertEquals(7, store.getTotalCount(), "empty notifKey never dedups");
    }

    private static void testClassifyAlertEdgeCases() {
        long now = 1_700_000_000_000L;

        // Confirmed audible ping overrides groupSummary/low importance
        NotificationLogStore.AlertResult r1 = NotificationLogStore.classifyAlert(
                true, 2, false, true, true, false, false, now - 2_000L, now);
        assertTrue(r1.audibleConfirmed && r1.alerted, "recent lastAudibleMs => audibleConfirmed + alerted");

        // Stale lastAudibleMs (>10s) is not audibleConfirmed
        NotificationLogStore.AlertResult r2 = NotificationLogStore.classifyAlert(
                true, 2, false, false, false, false, false, now - 15_000L, now);
        assertTrue(!r2.audibleConfirmed && !r2.alerted, "stale lastAudibleMs + LOW importance => silent");

        // Group summary suppressed when not audibleConfirmed
        NotificationLogStore.AlertResult r3 = NotificationLogStore.classifyAlert(
                true, 4, false, true, false, true, true, 0L, now);
        assertTrue(!r3.alerted, "FLAG_GROUP_SUMMARY suppressed");

        // Ambient suppressed when not audibleConfirmed
        NotificationLogStore.AlertResult r4 = NotificationLogStore.classifyAlert(
                true, 4, true, false, false, true, true, 0L, now);
        assertTrue(!r4.alerted, "ambient suppressed");

        // Ranking DEFAULT (3) & HIGH (4) non-ongoing alert
        NotificationLogStore.AlertResult r5 = NotificationLogStore.classifyAlert(
                true, 3, false, false, false, false, false, 0L, now);
        assertTrue(r5.alerted && !r5.audibleConfirmed, "IMPORTANCE_DEFAULT non-ongoing => alerted");

        // Ranking LOW (2) / MIN (1) silent
        NotificationLogStore.AlertResult r6 = NotificationLogStore.classifyAlert(
                true, 2, false, false, false, true, true, 0L, now);
        assertTrue(!r6.alerted, "IMPORTANCE_LOW => silent even with sound/vibrate");

        // Ongoing with ranking: silent unless hasSound or shouldVibrate
        NotificationLogStore.AlertResult r7 = NotificationLogStore.classifyAlert(
                true, 4, false, false, true, false, false, 0L, now);
        assertTrue(!r7.alerted, "ongoing silent => not alerted");

        NotificationLogStore.AlertResult r8 = NotificationLogStore.classifyAlert(
                true, 3, false, false, true, true, false, 0L, now);
        assertTrue(r8.alerted, "ongoing with sound on DEFAULT channel => alerted");

        // No-ranking fallback: non-ongoing with sound or vibrate => alerted; otherwise silent
        NotificationLogStore.AlertResult r9 = NotificationLogStore.classifyAlert(
                false, -1000, false, false, false, false, true, 0L, now);
        assertTrue(r9.alerted, "no ranking + non-ongoing + vibrate => alerted");

        NotificationLogStore.AlertResult r10 = NotificationLogStore.classifyAlert(
                false, -1000, false, false, false, false, false, 0L, now);
        assertTrue(!r10.alerted, "no ranking + no sound/vibrate => silent");

        NotificationLogStore.AlertResult r11 = NotificationLogStore.classifyAlert(
                false, -1000, false, false, true, true, true, 0L, now);
        assertTrue(!r11.alerted, "no ranking + ongoing => silent");
    }

    private static void testFilteringClearTruncationAndFormatting() {
        NotificationLogStore store = new NotificationLogStore(null);

        String longTitle = repeatChar('T', 200);
        String longText = repeatChar('B', 350);
        String longPkg = repeatChar('p', 160);
        String longLabel = repeatChar('L', 120);
        String longChanId = repeatChar('c', 140);
        String longChanName = repeatChar('N', 120);
        String longKey = repeatChar('k', 160);

        store.record(new NotificationLogStore.Entry(
                1000L, "  " + longPkg + "  ", " " + longLabel, "  " + longTitle + " ",
                longText + "  ", longChanId, longChanName, longKey,
                4, true, false, false, 1));
        store.record(new NotificationLogStore.Entry(
                2000L, "com.silent", "SilentApp", "  Quiet  ", "  Body  ",
                "ch", "Chan", "k2", 1, false, false, false, 1));

        List<NotificationLogStore.Entry> all = store.getEntries(false);
        assertEquals(2, all.size(), "all count");
        List<NotificationLogStore.Entry> pings = store.getEntries(true);
        assertEquals(1, pings.size(), "alertingOnly count");
        assertEquals(120, pings.get(0).title.length(), "title truncated to 120");
        assertEquals(240, pings.get(0).text.length(), "text truncated to 240");
        assertTrue(pings.get(0).packageName.length() <= 120, "packageName capped");
        assertTrue(pings.get(0).appLabel.length() <= 80, "appLabel capped");
        assertTrue(pings.get(0).channelId.length() <= 100, "channelId capped");
        assertTrue(pings.get(0).channelName.length() <= 80, "channelName capped");
        assertTrue(pings.get(0).notifKey.length() <= 120, "notifKey capped");
        assertEquals("Quiet", all.get(0).title, "title whitespace trimmed");

        assertEquals("HIGH", NotificationLogStore.formatImportance(4), "importance 4");
        assertEquals("DEFAULT", NotificationLogStore.formatImportance(3), "importance 3");
        assertEquals("LOW", NotificationLogStore.formatImportance(2), "importance 2");
        assertEquals("MIN", NotificationLogStore.formatImportance(1), "importance 1");
        assertEquals("NONE", NotificationLogStore.formatImportance(0), "importance 0");
        assertEquals("?", NotificationLogStore.formatImportance(-1000), "importance unknown");

        TimeZone utc = TimeZone.getTimeZone("UTC");
        Calendar cal = Calendar.getInstance(utc, Locale.US);
        cal.set(2026, Calendar.MARCH, 15, 14, 5, 9);
        cal.set(Calendar.MILLISECOND, 0);
        long nowMs = cal.getTimeInMillis();
        long earlierSameDay = nowMs - 2 * 3600_000L;
        long previousDay = nowMs - 24 * 3600_000L;

        assertEquals("12:05:09", NotificationLogStore.formatTimestamp(earlierSameDay, nowMs, utc),
                "same day formats HH:mm:ss");
        assertEquals("Mar 14 14:05", NotificationLogStore.formatTimestamp(previousDay, nowMs, utc),
                "earlier day formats MMM d HH:mm");

        store.clear();
        assertEquals(0, store.getTotalCount(), "clear empties store");
        assertEquals(0, store.getAlertingCount(), "clear resets alerting count");
    }

    private static String repeatChar(char c, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            sb.append(c);
        }
        return sb.toString();
    }

    private static void assertEquals(int expected, int actual, String msg) {
        if (expected != actual) {
            throw new AssertionError(msg + ": expected " + expected + ", got " + actual);
        }
        passed++;
    }

    private static void assertEquals(long expected, long actual, String msg) {
        if (expected != actual) {
            throw new AssertionError(msg + ": expected " + expected + ", got " + actual);
        }
        passed++;
    }

    private static void assertEquals(String expected, String actual, String msg) {
        if (!expected.equals(actual)) {
            throw new AssertionError(msg + ": expected '" + expected + "', got '" + actual + "'");
        }
        passed++;
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
        passed++;
    }
}
