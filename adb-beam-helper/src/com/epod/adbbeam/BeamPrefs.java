package com.epod.adbbeam;

import android.content.Context;
import android.content.SharedPreferences;

import com.epod.utilities.AdbBeamPolicy;

import java.util.List;
import java.util.Map;

/**
 * Private SharedPreferences store for ADB Beam targets, cached port, and last beam outcome.
 */
final class BeamPrefs {
    private static final String PREFS_NAME = "adb_beam_prefs";

    private static final String KEY_TARGETS = "beam_targets";
    private static final String KEY_LAST_ADB_PORT = "last_adb_port";
    private static final String KEY_SHOW_TASKER_TOAST = "show_tasker_toast";

    private static final String KEY_LAST_RUN_AT_MS = "last_run_at_ms";
    private static final String KEY_LAST_RUN_OK = "last_run_ok";
    private static final String KEY_LAST_RUN_SUMMARY = "last_run_summary";
    private static final String KEY_LAST_RUN_ENDPOINT = "last_run_endpoint";
    private static final String KEY_LAST_TARGET_STATUSES = "last_target_statuses";

    private static final String KEY_LAST_SUCCESS_ENDPOINT = "last_success_endpoint";
    private static final String KEY_LAST_SUCCESS_AT_MS = "last_success_at_ms";

    private BeamPrefs() {}

    static final class LastRun {
        final long timestampMs;
        final boolean ok;
        final String summary;
        final String endpoint;
        final Map<String, String> targetStatuses;

        LastRun(long timestampMs, boolean ok, String summary, String endpoint, Map<String, String> targetStatuses) {
            this.timestampMs = timestampMs;
            this.ok = ok;
            this.summary = summary != null ? summary : "";
            this.endpoint = endpoint != null ? endpoint : "";
            this.targetStatuses = targetStatuses;
        }
    }

    private static SharedPreferences get(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    static List<AdbBeamPolicy.Target> getTargets(Context context) {
        String raw = get(context).getString(KEY_TARGETS, "");
        return AdbBeamPolicy.parseTargets(raw);
    }

    static boolean hasTargets(Context context) {
        return AdbBeamPolicy.hasValidTargets(getTargets(context));
    }

    static void setTargets(Context context, List<AdbBeamPolicy.Target> targets) {
        String serialized = AdbBeamPolicy.serializeTargets(targets);
        get(context).edit()
                .putString(KEY_TARGETS, serialized)
                .remove(KEY_LAST_SUCCESS_ENDPOINT)
                .remove(KEY_LAST_SUCCESS_AT_MS)
                .commit();
    }

    static boolean upsertTarget(Context context, AdbBeamPolicy.Target target) {
        List<AdbBeamPolicy.Target> updated = AdbBeamPolicy.upsertTarget(getTargets(context), target);
        if (updated == null) {
            return false;
        }
        setTargets(context, updated);
        return true;
    }

    static void removeTarget(Context context, String host) {
        List<AdbBeamPolicy.Target> updated = AdbBeamPolicy.removeTargetByHost(getTargets(context), host);
        setTargets(context, updated);
    }

    static void clearTargets(Context context) {
        get(context).edit()
                .remove(KEY_TARGETS)
                .remove(KEY_LAST_SUCCESS_ENDPOINT)
                .remove(KEY_LAST_SUCCESS_AT_MS)
                .remove(KEY_LAST_TARGET_STATUSES)
                .commit();
    }

    static int getLastAdbPort(Context context) {
        int port = get(context).getInt(KEY_LAST_ADB_PORT, 0);
        return AdbBeamPolicy.isValidAdbPort(port) ? port : 0;
    }

    static void setLastAdbPort(Context context, int port) {
        get(context).edit().putInt(KEY_LAST_ADB_PORT, AdbBeamPolicy.isValidAdbPort(port) ? port : 0).commit();
    }

    static boolean isShowTaskerToast(Context context) {
        return get(context).getBoolean(KEY_SHOW_TASKER_TOAST, false);
    }

    static void setShowTaskerToast(Context context, boolean enabled) {
        get(context).edit().putBoolean(KEY_SHOW_TASKER_TOAST, enabled).apply();
    }

    static String getLastSuccessEndpoint(Context context) {
        return get(context).getString(KEY_LAST_SUCCESS_ENDPOINT, "");
    }

    static long getLastSuccessAtMs(Context context) {
        return get(context).getLong(KEY_LAST_SUCCESS_AT_MS, 0L);
    }

    static void recordRun(
            Context context,
            long nowMs,
            boolean ok,
            boolean anyConnected,
            String summary,
            String endpoint,
            Map<String, String> targetStatuses) {
        SharedPreferences.Editor editor = get(context).edit()
                .putLong(KEY_LAST_RUN_AT_MS, nowMs)
                .putBoolean(KEY_LAST_RUN_OK, ok)
                .putString(KEY_LAST_RUN_SUMMARY, summary != null ? summary : "")
                .putString(KEY_LAST_RUN_ENDPOINT, endpoint != null ? endpoint : "")
                .putString(KEY_LAST_TARGET_STATUSES, BeamRunPolicy.serializeTargetStatuses(targetStatuses));
        if (ok && anyConnected && endpoint != null && !endpoint.isEmpty()) {
            editor.putString(KEY_LAST_SUCCESS_ENDPOINT, endpoint)
                    .putLong(KEY_LAST_SUCCESS_AT_MS, nowMs);
        }
        editor.commit();
    }

    static LastRun getLastRun(Context context) {
        SharedPreferences sp = get(context);
        long ts = sp.getLong(KEY_LAST_RUN_AT_MS, 0L);
        boolean ok = sp.getBoolean(KEY_LAST_RUN_OK, false);
        String summary = sp.getString(KEY_LAST_RUN_SUMMARY, "");
        String endpoint = sp.getString(KEY_LAST_RUN_ENDPOINT, "");
        Map<String, String> statuses = BeamRunPolicy.parseTargetStatuses(
                sp.getString(KEY_LAST_TARGET_STATUSES, ""));
        return new LastRun(ts, ok, summary, endpoint, statuses);
    }
}
