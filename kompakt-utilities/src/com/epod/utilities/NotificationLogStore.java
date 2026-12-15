package com.epod.utilities;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Pure Java 11 thread-safe ring-buffered store and alert classifier for the notification log.
 * Zero android.* imports so it compiles and tests directly on the JVM.
 */
public final class NotificationLogStore {
    public static final int MAX_ENTRIES = 100;
    public static final int IMPORTANCE_UNKNOWN = -1000;
    private static final String FORMAT_VERSION = "1";
    private static final long AUDIBLE_WINDOW_MS = 10_000L;
    private static final long DEDUP_WINDOW_MS = 5_000L;

    private static final int MAX_PACKAGE_LEN = 120;
    private static final int MAX_LABEL_LEN = 80;
    private static final int MAX_TITLE_LEN = 120;
    private static final int MAX_TEXT_LEN = 240;
    private static final int MAX_CHANNEL_ID_LEN = 100;
    private static final int MAX_CHANNEL_NAME_LEN = 80;
    private static final int MAX_KEY_LEN = 120;

    public static final class AlertResult {
        public final boolean alerted;
        public final boolean audibleConfirmed;

        public AlertResult(boolean alerted, boolean audibleConfirmed) {
            this.alerted = alerted;
            this.audibleConfirmed = audibleConfirmed;
        }
    }

    public static final class Entry {
        public final long timestampMs;
        public final long firstTimestampMs;
        public final String packageName;
        public final String appLabel;
        public final String title;
        public final String text;
        public final String channelId;
        public final String channelName;
        public final String notifKey;
        public final int importance;
        public final boolean alerted;
        public final boolean audibleConfirmed;
        public final boolean ongoing;
        public final int repeatCount;

        public Entry(
                long timestampMs,
                String packageName,
                String appLabel,
                String title,
                String text,
                String channelId,
                String channelName,
                String notifKey,
                int importance,
                boolean alerted,
                boolean audibleConfirmed,
                boolean ongoing,
                int repeatCount) {
            this(timestampMs, timestampMs, packageName, appLabel, title, text,
                    channelId, channelName, notifKey, importance, alerted,
                    audibleConfirmed, ongoing, repeatCount);
        }

        private Entry(
                long timestampMs,
                long firstTimestampMs,
                String packageName,
                String appLabel,
                String title,
                String text,
                String channelId,
                String channelName,
                String notifKey,
                int importance,
                boolean alerted,
                boolean audibleConfirmed,
                boolean ongoing,
                int repeatCount) {
            this.timestampMs = timestampMs;
            this.firstTimestampMs = firstTimestampMs;
            this.packageName = sanitize(packageName, MAX_PACKAGE_LEN);
            this.appLabel = sanitize(appLabel, MAX_LABEL_LEN);
            this.title = sanitize(title, MAX_TITLE_LEN);
            this.text = sanitize(text, MAX_TEXT_LEN);
            this.channelId = sanitize(channelId, MAX_CHANNEL_ID_LEN);
            this.channelName = sanitize(channelName, MAX_CHANNEL_NAME_LEN);
            this.notifKey = sanitize(notifKey, MAX_KEY_LEN);
            this.importance = importance;
            this.alerted = alerted;
            this.audibleConfirmed = audibleConfirmed;
            this.ongoing = ongoing;
            this.repeatCount = Math.max(1, repeatCount);
        }

        private Entry withRepeat(long newTimestampMs, int newRepeatCount) {
            return new Entry(
                    newTimestampMs,
                    firstTimestampMs,
                    packageName,
                    appLabel,
                    title,
                    text,
                    channelId,
                    channelName,
                    notifKey,
                    importance,
                    alerted,
                    audibleConfirmed,
                    ongoing,
                    newRepeatCount);
        }
    }

    private final File file;
    private final List<Entry> entries = new ArrayList<>();
    private final Object ioLock = new Object();

    public NotificationLogStore(File file) {
        this.file = file;
    }

    public static AlertResult classifyAlert(
            boolean hasRanking,
            int importance,
            boolean isAmbient,
            boolean isGroupSummary,
            boolean isOngoing,
            boolean hasSound,
            boolean shouldVibrate,
            long lastAudibleMs,
            long nowMs) {
        boolean audibleConfirmed = lastAudibleMs > 0 && Math.abs(nowMs - lastAudibleMs) <= AUDIBLE_WINDOW_MS;
        boolean alerted = audibleConfirmed || (!isGroupSummary && !isAmbient && (
                (hasRanking && importance >= 3 && (!isOngoing || hasSound || shouldVibrate))
                || (!hasRanking && !isOngoing && (hasSound || shouldVibrate))
        ));
        return new AlertResult(alerted, audibleConfirmed);
    }

    public void load() {
        synchronized (ioLock) {
            List<Entry> loaded = new ArrayList<>();
            if (file != null && file.isFile()) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        new FileInputStream(file), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.isEmpty()) {
                            continue;
                        }
                        Entry parsed = parseLine(line);
                        if (parsed != null) {
                            loaded.add(parsed);
                            if (loaded.size() >= MAX_ENTRIES) {
                                break;
                            }
                        }
                    }
                } catch (IOException ignored) {
                    // Best-effort load; keep whatever valid lines were read before error.
                }
            }
            synchronized (this) {
                entries.clear();
                entries.addAll(loaded);
            }
        }
    }

    public void save() {
        if (file == null) {
            return;
        }
        synchronized (ioLock) {
            List<Entry> snapshot;
            synchronized (this) {
                snapshot = new ArrayList<>(entries);
            }
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            File tmp = new File(file.getPath() + ".tmp");
            try {
                try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                        new FileOutputStream(tmp, false), StandardCharsets.UTF_8))) {
                    for (Entry e : snapshot) {
                        writer.write(encodeLine(e));
                        writer.write('\n');
                    }
                }
                try {
                    Files.move(tmp.toPath(), file.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicEx) {
                    try {
                        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException moveEx) {
                        if (!tmp.renameTo(file)) {
                            tmp.delete();
                        }
                    }
                }
            } catch (IOException ignored) {
                tmp.delete();
            }
        }
    }

    public synchronized void record(Entry entry) {
        if (entry == null) {
            return;
        }
        if (!entries.isEmpty()) {
            Entry newest = entries.get(0);
            if (!entry.notifKey.isEmpty()
                    && entry.notifKey.equals(newest.notifKey)
                    && entry.packageName.equals(newest.packageName)
                    && entry.title.equals(newest.title)
                    && entry.text.equals(newest.text)
                    && entry.channelId.equals(newest.channelId)) {
                boolean silentOngoingUpdate = entry.ongoing && !entry.alerted
                        && newest.ongoing && !newest.alerted;
                boolean rapidIdenticalAlertState = Math.abs(entry.timestampMs - newest.timestampMs) <= DEDUP_WINDOW_MS
                        && entry.alerted == newest.alerted
                        && entry.audibleConfirmed == newest.audibleConfirmed;
                if (silentOngoingUpdate || rapidIdenticalAlertState) {
                    entries.set(0, newest.withRepeat(entry.timestampMs, newest.repeatCount + 1));
                    return;
                }
            }
        }
        entries.add(0, entry);
        while (entries.size() > MAX_ENTRIES) {
            entries.remove(entries.size() - 1);
        }
    }

    public synchronized int mergeActive(List<Entry> activeEntries) {
        if (activeEntries == null || activeEntries.isEmpty()) {
            return 0;
        }
        int added = 0;
        for (Entry a : activeEntries) {
            if (a == null || containsEquivalent(a)) {
                continue;
            }
            entries.add(a);
            added++;
        }
        if (added > 0) {
            entries.sort((e1, e2) -> Long.compare(e2.timestampMs, e1.timestampMs));
            while (entries.size() > MAX_ENTRIES) {
                entries.remove(entries.size() - 1);
            }
        }
        return added;
    }

    private boolean containsEquivalent(Entry candidate) {
        boolean hasKey = !candidate.notifKey.isEmpty();
        for (Entry e : entries) {
            if (hasKey) {
                if (candidate.notifKey.equals(e.notifKey)
                        && candidate.packageName.equals(e.packageName)
                        && candidate.title.equals(e.title)
                        && candidate.text.equals(e.text)
                        && candidate.channelId.equals(e.channelId)) {
                    return true;
                }
            } else {
                if (candidate.packageName.equals(e.packageName)
                        && candidate.title.equals(e.title)
                        && candidate.text.equals(e.text)
                        && candidate.channelId.equals(e.channelId)
                        && candidate.timestampMs == e.timestampMs) {
                    return true;
                }
            }
        }
        return false;
    }

    public synchronized List<Entry> getEntries(boolean alertingOnly) {
        if (!alertingOnly) {
            return new ArrayList<>(entries);
        }
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) {
            if (e.alerted) {
                out.add(e);
            }
        }
        return out;
    }

    public synchronized int getTotalCount() {
        return entries.size();
    }

    public synchronized int getAlertingCount() {
        int count = 0;
        for (Entry e : entries) {
            if (e.alerted) {
                count++;
            }
        }
        return count;
    }

    public synchronized void clear() {
        entries.clear();
    }

    public static String formatImportance(int importance) {
        switch (importance) {
            case 5:
            case 4:
                return "HIGH";
            case 3:
                return "DEFAULT";
            case 2:
                return "LOW";
            case 1:
                return "MIN";
            case 0:
                return "NONE";
            default:
                return "?";
        }
    }

    public static String formatTimestamp(long epochMs, long nowMs, TimeZone tz) {
        TimeZone zone = tz != null ? tz : TimeZone.getDefault();
        Calendar epochCal = Calendar.getInstance(zone, Locale.US);
        epochCal.setTimeInMillis(epochMs);
        Calendar nowCal = Calendar.getInstance(zone, Locale.US);
        nowCal.setTimeInMillis(nowMs);

        boolean sameDay = epochCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)
                && epochCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR);
        String pattern = sameDay ? "HH:mm:ss" : "MMM d HH:mm";
        SimpleDateFormat fmt = new SimpleDateFormat(pattern, Locale.US);
        fmt.setTimeZone(zone);
        return fmt.format(new Date(epochMs));
    }

    private static String sanitize(String raw, int maxLen) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.length() <= maxLen) {
            return trimmed;
        }
        return trimmed.substring(0, maxLen).trim();
    }

    private static String encodeLine(Entry e) {
        StringBuilder sb = new StringBuilder(192);
        sb.append(FORMAT_VERSION).append('\t');
        sb.append(e.timestampMs).append('\t');
        sb.append(escape(e.packageName)).append('\t');
        sb.append(escape(e.appLabel)).append('\t');
        sb.append(escape(e.title)).append('\t');
        sb.append(escape(e.text)).append('\t');
        sb.append(escape(e.channelId)).append('\t');
        sb.append(escape(e.channelName)).append('\t');
        sb.append(escape(e.notifKey)).append('\t');
        sb.append(e.importance).append('\t');
        sb.append(e.alerted ? '1' : '0').append('\t');
        sb.append(e.audibleConfirmed ? '1' : '0').append('\t');
        sb.append(e.ongoing ? '1' : '0').append('\t');
        sb.append(e.repeatCount);
        return sb.toString();
    }

    private static Entry parseLine(String line) {
        String[] cols = line.split("\t", -1);
        if (cols.length != 14 || !FORMAT_VERSION.equals(cols[0])) {
            return null;
        }
        try {
            long ts = Long.parseLong(cols[1]);
            String pkg = unescape(cols[2]);
            String appLabel = unescape(cols[3]);
            String title = unescape(cols[4]);
            String text = unescape(cols[5]);
            String channelId = unescape(cols[6]);
            String channelName = unescape(cols[7]);
            String notifKey = unescape(cols[8]);
            int importance = Integer.parseInt(cols[9]);
            boolean alerted = parseBool(cols[10]);
            boolean audibleConfirmed = parseBool(cols[11]);
            boolean ongoing = parseBool(cols[12]);
            int repeatCount = Integer.parseInt(cols[13]);
            if (repeatCount < 1) {
                repeatCount = 1;
            }
            return new Entry(ts, pkg, appLabel, title, text, channelId, channelName,
                    notifKey, importance, alerted, audibleConfirmed, ongoing, repeatCount);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static boolean parseBool(String s) {
        return "1".equals(s) || "true".equalsIgnoreCase(s);
    }

    static String escape(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                default:
                    sb.append(c);
                    break;
            }
        }
        return sb.toString();
    }

    static String unescape(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(i + 1);
                switch (next) {
                    case '\\':
                        sb.append('\\');
                        i++;
                        break;
                    case 't':
                        sb.append('\t');
                        i++;
                        break;
                    case 'n':
                        sb.append('\n');
                        i++;
                        break;
                    case 'r':
                        sb.append('\r');
                        i++;
                        break;
                    default:
                        sb.append(c);
                        break;
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
