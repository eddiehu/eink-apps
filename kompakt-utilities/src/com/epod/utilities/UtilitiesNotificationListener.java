package com.epod.utilities;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Captures posted notifications and exposes active notification snapshots for NotificationLogActivity.
 */
public class UtilitiesNotificationListener extends NotificationListenerService {
    private static final String TAG = "UtilitiesNotifListener";
    private static final String LOG_FILE_NAME = "notification_log.tsv";
    private static final int MAX_LABEL_CACHE = 200;
    private static final long SAVE_DEBOUNCE_MS = 500L;

    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "notif-log-io");
        t.setDaemon(true);
        return t;
    });
    private static final Object STORE_LOCK = new Object();
    private static final Map<String, String> APP_LABEL_CACHE = new HashMap<>();

    private static volatile NotificationLogStore sStore;
    private static volatile UtilitiesNotificationListener sInstance;
    static volatile boolean connected = false;

    private static final AtomicBoolean SAVE_SCHEDULED = new AtomicBoolean(false);
    private static final Runnable DEBOUNCED_SAVE_RUNNABLE = () -> {
        SAVE_SCHEDULED.set(false);
        NotificationLogStore store = sStore;
        if (store != null) {
            IO_EXECUTOR.execute(store::save);
        }
    };

    static NotificationLogStore getStore(Context ctx) {
        NotificationLogStore local = sStore;
        if (local == null) {
            synchronized (STORE_LOCK) {
                local = sStore;
                if (local == null) {
                    File file = new File(ctx.getApplicationContext().getFilesDir(), LOG_FILE_NAME);
                    local = new NotificationLogStore(file);
                    local.load();
                    sStore = local;
                }
            }
        }
        return local;
    }

    private static void scheduleSave(NotificationLogStore store) {
        if (store == null) {
            return;
        }
        if (SAVE_SCHEDULED.compareAndSet(false, true)) {
            MAIN_HANDLER.postDelayed(DEBOUNCED_SAVE_RUNNABLE, SAVE_DEBOUNCE_MS);
        }
    }

    private static void flushSaveNow(NotificationLogStore store) {
        MAIN_HANDLER.removeCallbacks(DEBOUNCED_SAVE_RUNNABLE);
        SAVE_SCHEDULED.set(false);
        if (store != null) {
            IO_EXECUTOR.execute(store::save);
        }
    }

    static void clearLog(Context ctx) {
        NotificationLogStore store = getStore(ctx);
        store.clear();
        flushSaveNow(store);
        notifyListeners();
    }

    static void syncActiveIntoLog(Context ctx) {
        if (ctx == null || !Prefs.isNotificationLogEnabled(ctx) || sInstance == null || !connected) {
            return;
        }
        List<NotificationLogStore.Entry> active = getActiveSnapshot(ctx);
        NotificationLogStore store = getStore(ctx);
        if (store.mergeActive(active) > 0) {
            scheduleSave(store);
            notifyListeners();
        }
    }

    static void loadActiveSnapshotAsync(Context ctx, Consumer<List<NotificationLogStore.Entry>> callback) {
        if (callback == null) {
            return;
        }
        Context app = ctx != null ? ctx.getApplicationContext() : null;
        IO_EXECUTOR.execute(() -> {
            List<NotificationLogStore.Entry> snapshot = getActiveSnapshot(app);
            MAIN_HANDLER.post(() -> callback.accept(snapshot));
        });
    }

    static boolean isConnected() {
        return connected;
    }

    static boolean isAccessGranted(Context ctx) {
        if (connected) {
            return true;
        }
        Context app = ctx.getApplicationContext();
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                return nm.isNotificationListenerAccessGranted(
                        new ComponentName(app, UtilitiesNotificationListener.class));
            }
        } catch (RuntimeException ignored) {
        }
        String flat = Settings.Secure.getString(
                app.getContentResolver(), "enabled_notification_listeners");
        if (flat == null || flat.isEmpty()) {
            return false;
        }
        String pkg = app.getPackageName();
        String full = pkg + "/" + UtilitiesNotificationListener.class.getName();
        String shortName = pkg + "/." + UtilitiesNotificationListener.class.getSimpleName();
        ComponentName target = new ComponentName(pkg, UtilitiesNotificationListener.class.getName());
        String[] parts = flat.split(":");
        for (String part : parts) {
            String trimmed = part.trim();
            if (full.equals(trimmed) || shortName.equals(trimmed)) {
                return true;
            }
            ComponentName cn = ComponentName.unflattenFromString(trimmed);
            if (target.equals(cn)) {
                return true;
            }
        }
        return false;
    }

    static void addListener(Runnable listener) {
        if (listener != null) {
            LISTENERS.addIfAbsent(listener);
        }
    }

    static void removeListener(Runnable listener) {
        if (listener != null) {
            LISTENERS.remove(listener);
        }
    }

    private static void notifyListeners() {
        MAIN_HANDLER.post(() -> {
            for (Runnable r : LISTENERS) {
                try {
                    r.run();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    static List<NotificationLogStore.Entry> getActiveSnapshot(Context ctx) {
        UtilitiesNotificationListener svc = sInstance;
        if (svc == null || !connected) {
            return Collections.emptyList();
        }
        try {
            StatusBarNotification[] active = svc.getActiveNotifications();
            if (active == null || active.length == 0) {
                return Collections.emptyList();
            }
            RankingMap rankingMap = svc.getCurrentRanking();
            long nowMs = System.currentTimeMillis();
            List<NotificationLogStore.Entry> result = new ArrayList<>(active.length);
            for (StatusBarNotification sbn : active) {
                try {
                    NotificationLogStore.Entry entry = buildEntry(svc, sbn, rankingMap, nowMs);
                    if (entry != null) {
                        result.add(entry);
                    }
                } catch (RuntimeException ex) {
                    Log.w(TAG, "Skipping malformed active notification", ex);
                }
            }
            Collections.sort(result, new Comparator<NotificationLogStore.Entry>() {
                @Override
                public int compare(NotificationLogStore.Entry a, NotificationLogStore.Entry b) {
                    return Long.compare(b.timestampMs, a.timestampMs);
                }
            });
            return result;
        } catch (RuntimeException ex) {
            return Collections.emptyList();
        }
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        sInstance = this;
        connected = true;
        getStore(this);
        syncActiveIntoLog(this);
        notifyListeners();
    }

    @Override
    public void onListenerDisconnected() {
        flushSaveNow(sStore);
        if (sInstance == this) {
            connected = false;
            sInstance = null;
            notifyListeners();
        }
        super.onListenerDisconnected();
    }

    @Override
    public void onDestroy() {
        flushSaveNow(sStore);
        if (sInstance == this) {
            connected = false;
            sInstance = null;
            notifyListeners();
        }
        super.onDestroy();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        handleNotificationPosted(sbn, getCurrentRankingSafe());
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn, RankingMap rankingMap) {
        handleNotificationPosted(sbn, rankingMap != null ? rankingMap : getCurrentRankingSafe());
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        notifyListeners();
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn, RankingMap rankingMap, int reason) {
        notifyListeners();
    }

    private RankingMap getCurrentRankingSafe() {
        try {
            return getCurrentRanking();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private void handleNotificationPosted(StatusBarNotification sbn, RankingMap rankingMap) {
        if (!Prefs.isNotificationLogEnabled(this) || sbn == null || sbn.getNotification() == null) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        NotificationLogStore.Entry entry;
        try {
            entry = buildEntry(this, sbn, rankingMap, nowMs);
        } catch (RuntimeException ex) {
            Log.w(TAG, "Failed to parse posted notification", ex);
            return;
        }
        if (entry == null) {
            return;
        }
        NotificationLogStore store = getStore(this);
        store.record(entry);
        scheduleSave(store);
        notifyListeners();
    }

    private static NotificationLogStore.Entry buildEntry(
            Context ctx,
            StatusBarNotification sbn,
            RankingMap rankingMap,
            long nowMs) {
        if (sbn == null || sbn.getNotification() == null) {
            return null;
        }
        Notification n = sbn.getNotification();
        Bundle extras = n.extras;

        String title = firstNonEmpty(
                extractExtra(extras, Notification.EXTRA_TITLE),
                extractExtra(extras, Notification.EXTRA_TITLE_BIG),
                n.tickerText != null ? n.tickerText.toString() : "");

        String text = firstNonEmpty(
                extractExtra(extras, Notification.EXTRA_BIG_TEXT),
                extractExtra(extras, Notification.EXTRA_TEXT),
                extractExtra(extras, Notification.EXTRA_SUB_TEXT),
                extractExtra(extras, Notification.EXTRA_SUMMARY_TEXT));

        String pkg = sbn.getPackageName() != null ? sbn.getPackageName() : "";
        String notifKey = sbn.getKey() != null ? sbn.getKey() : "";
        long postTime = sbn.getPostTime() > 0 ? sbn.getPostTime() : nowMs;
        String channelId = n.getChannelId() != null ? n.getChannelId() : "";
        String channelName = "";

        boolean isGroupSummary = (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0;
        boolean isOngoing = (n.flags & Notification.FLAG_ONGOING_EVENT) != 0;
        boolean hasSound = n.sound != null || (n.defaults & Notification.DEFAULT_SOUND) != 0;
        boolean shouldVibrate = (n.vibrate != null && n.vibrate.length > 0)
                || (n.defaults & Notification.DEFAULT_VIBRATE) != 0;

        boolean hasRanking = false;
        int importance = NotificationLogStore.IMPORTANCE_UNKNOWN;
        boolean isAmbient = false;
        long lastAudibleMs = 0L;

        if (rankingMap != null && !notifKey.isEmpty()) {
            Ranking ranking = new Ranking();
            if (rankingMap.getRanking(notifKey, ranking)) {
                hasRanking = true;
                importance = ranking.getImportance();
                isAmbient = ranking.isAmbient();
                NotificationChannel ch = ranking.getChannel();
                if (ch != null) {
                    if (channelId.isEmpty() && ch.getId() != null) {
                        channelId = ch.getId();
                    }
                    if (ch.getName() != null) {
                        channelName = ch.getName().toString();
                    }
                    if (ch.getSound() != null) {
                        hasSound = true;
                    }
                    if (ch.shouldVibrate()) {
                        shouldVibrate = true;
                    }
                }
                if (Build.VERSION.SDK_INT >= 29) {
                    lastAudibleMs = ranking.getLastAudiblyAlertedMillis();
                }
            }
        }

        String appLabel = resolveAppLabel(ctx, pkg);
        NotificationLogStore.AlertResult alert = NotificationLogStore.classifyAlert(
                hasRanking,
                importance,
                isAmbient,
                isGroupSummary,
                isOngoing,
                hasSound,
                shouldVibrate,
                lastAudibleMs,
                nowMs);

        return new NotificationLogStore.Entry(
                postTime,
                pkg,
                appLabel,
                title,
                text,
                channelId,
                channelName,
                notifKey,
                importance,
                alert.alerted,
                alert.audibleConfirmed,
                isOngoing,
                1);
    }

    private static String extractExtra(Bundle extras, String key) {
        if (extras == null) {
            return "";
        }
        try {
            CharSequence cs = extras.getCharSequence(key);
            return cs != null ? cs.toString() : "";
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private static String firstNonEmpty(String... candidates) {
        for (String s : candidates) {
            if (s != null && !s.trim().isEmpty()) {
                return s;
            }
        }
        return "";
    }

    private static String resolveAppLabel(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return "";
        }
        synchronized (APP_LABEL_CACHE) {
            String cached = APP_LABEL_CACHE.get(pkg);
            if (cached != null) {
                return cached;
            }
        }
        String resolved = pkg;
        try {
            PackageManager pm = ctx.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence label = pm.getApplicationLabel(ai);
            if (label != null && label.length() > 0) {
                resolved = label.toString();
            }
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
        }
        synchronized (APP_LABEL_CACHE) {
            if (APP_LABEL_CACHE.size() >= MAX_LABEL_CACHE) {
                APP_LABEL_CACHE.clear();
            }
            APP_LABEL_CACHE.put(pkg, resolved);
        }
        return resolved;
    }
}
