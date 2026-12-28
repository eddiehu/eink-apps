package com.epod.adbbeam;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Exported broadcast entrypoint invoked by Tasker ("Send Intent") or adb shell when
 * Tailscale + Wi-Fi + Wireless ADB conditions are met.
 * Runs bounded async discovery + parallel beam via goAsync() with a strict 8.5s ceiling.
 */
public final class BeamTriggerReceiver extends BroadcastReceiver {
    private static final String TAG = "BeamTriggerReceiver";
    private static final long BROADCAST_WORK_BUDGET_MS = 7_500L;
    private static final long GO_ASYNC_DEADLINE_MS = 8_500L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        if (!BeamRunPolicy.ACTION_BEAM_NOW.equals(intent.getAction())) {
            return;
        }

        boolean force = readBooleanExtra(intent, "force", false);
        int delayMs = BeamRunPolicy.clampDelayMs(readIntExtra(intent, "delay_ms", 0));
        boolean defaultToast = BeamPrefs.isShowTaskerToast(context);
        boolean showToast = readBooleanExtra(intent, "toast", defaultToast);

        final PendingResult pendingResult = goAsync();
        final AtomicBoolean finished = new AtomicBoolean(false);
        final Runnable safetyDeadline = () -> {
            if (finished.compareAndSet(false, true)) {
                Log.w(TAG, "goAsync deadline reached before beam completed");
                safeFinish(pendingResult, Activity.RESULT_CANCELED, "Timed out");
            }
        };
        MAIN.postDelayed(safetyDeadline, GO_ASYNC_DEADLINE_MS);

        BeamRunner.runAsync(context, force, delayMs, showToast, BROADCAST_WORK_BUDGET_MS, outcome -> {
            MAIN.removeCallbacks(safetyDeadline);
            if (finished.compareAndSet(false, true)) {
                int code = outcome.ok ? Activity.RESULT_OK : Activity.RESULT_CANCELED;
                safeFinish(pendingResult, code, outcome.summary);
            }
        });
    }

    private static void safeFinish(PendingResult pendingResult, int code, String data) {
        try {
            pendingResult.setResultCode(code);
            pendingResult.setResultData(data != null ? data : "");
        } catch (RuntimeException ignored) {
        }
        try {
            pendingResult.finish();
        } catch (RuntimeException ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean readBooleanExtra(Intent intent, String key, boolean defaultValue) {
        try {
            Bundle extras = intent.getExtras();
            if (extras == null || !extras.containsKey(key)) {
                return defaultValue;
            }
            Object raw = extras.get(key);
            if (raw instanceof Boolean) {
                return (Boolean) raw;
            }
            if (raw instanceof Number) {
                return ((Number) raw).intValue() != 0;
            }
            if (raw instanceof String) {
                String s = ((String) raw).trim();
                if ("true".equalsIgnoreCase(s) || "1".equals(s) || "yes".equalsIgnoreCase(s)) {
                    return true;
                }
                if ("false".equalsIgnoreCase(s) || "0".equals(s) || "no".equalsIgnoreCase(s)) {
                    return false;
                }
            }
        } catch (RuntimeException ignored) {
        }
        return defaultValue;
    }

    @SuppressWarnings("deprecation")
    private static int readIntExtra(Intent intent, String key, int defaultValue) {
        try {
            Bundle extras = intent.getExtras();
            if (extras == null || !extras.containsKey(key)) {
                return defaultValue;
            }
            Object raw = extras.get(key);
            if (raw instanceof Number) {
                return ((Number) raw).intValue();
            }
            if (raw instanceof String) {
                return Integer.parseInt(((String) raw).trim());
            }
        } catch (RuntimeException ignored) {
        }
        return defaultValue;
    }
}
