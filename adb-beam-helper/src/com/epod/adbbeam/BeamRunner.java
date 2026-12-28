package com.epod.adbbeam;

import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.TileService;
import android.util.Log;
import android.widget.Toast;

import com.epod.utilities.AdbBeamClient;
import com.epod.utilities.AdbBeamPolicy;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single-flight orchestrator for Wireless ADB discovery and parallel multi-target Tailscale beaming.
 */
final class BeamRunner {
    private static final String TAG = "AdbBeamRunner";
    private static final long NSD_TIMEOUT_MS = 3_000L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "adb-beam-runner");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static final Set<Runnable> STATE_LISTENERS = new CopyOnWriteArraySet<>();

    private BeamRunner() {}

    static final class Outcome {
        final boolean ok;
        final boolean skipped;
        final String endpoint;
        final String summary;
        final Map<String, String> targetStatuses;

        Outcome(boolean ok, boolean skipped, String endpoint, String summary, Map<String, String> targetStatuses) {
            this.ok = ok;
            this.skipped = skipped;
            this.endpoint = endpoint != null ? endpoint : "";
            this.summary = summary != null ? summary : "";
            this.targetStatuses = targetStatuses != null ? targetStatuses : Collections.emptyMap();
        }
    }

    interface Callback {
        void onComplete(Outcome outcome);
    }

    static boolean isRunning() {
        return RUNNING.get();
    }

    static void addStateListener(Runnable listener) {
        if (listener != null) {
            STATE_LISTENERS.add(listener);
        }
    }

    static void removeStateListener(Runnable listener) {
        if (listener != null) {
            STATE_LISTENERS.remove(listener);
        }
    }

    static void notifyStateChanged(Context context) {
        for (Runnable listener : STATE_LISTENERS) {
            MAIN.post(listener);
        }
        if (context != null) {
            try {
                TileService.requestListeningState(
                        context.getApplicationContext(),
                        new ComponentName(context.getApplicationContext(), BeamTileService.class));
            } catch (RuntimeException ignored) {
            }
        }
    }

    static void runAsync(
            Context context,
            boolean force,
            int delayMs,
            boolean showToast,
            long totalBudgetMs,
            Callback callback) {
        final Context appContext = context.getApplicationContext();
        final int clampedDelay = BeamRunPolicy.clampDelayMs(delayMs);

        if (!RUNNING.compareAndSet(false, true)) {
            Outcome busy = new Outcome(false, true, "", "Beam already in progress", Collections.emptyMap());
            deliverCallback(callback, busy);
            return;
        }
        notifyStateChanged(appContext);

        EXECUTOR.execute(() -> {
            Outcome outcome;
            try {
                outcome = executeBeam(appContext, force, clampedDelay, totalBudgetMs);
            } catch (RuntimeException e) {
                Log.w(TAG, "Unexpected beam error", e);
                outcome = new Outcome(false, false, "", "Beam error", Collections.emptyMap());
            } finally {
                RUNNING.set(false);
            }

            final Outcome finalOutcome = outcome;
            notifyStateChanged(appContext);
            if (showToast && !finalOutcome.summary.isEmpty()) {
                MAIN.post(() -> Toast.makeText(
                        appContext,
                        "ADB Beam: " + finalOutcome.summary,
                        Toast.LENGTH_SHORT).show());
            }
            deliverCallback(callback, finalOutcome);
        });
    }

    private static Outcome executeBeam(Context appContext, boolean force, int delayMs, long totalBudgetMs) {
        final long deadlineMs = totalBudgetMs > 0L ? (System.currentTimeMillis() + totalBudgetMs) : 0L;
        if (delayMs > 0) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Outcome(false, true, "", "Interrupted", Collections.emptyMap());
            }
        }

        List<AdbBeamPolicy.Target> targets = BeamPrefs.getTargets(appContext);
        boolean hasTargets = AdbBeamPolicy.hasValidTargets(targets);
        boolean adbEnabled = NetworkInspect.isWirelessAdbEnabled(appContext);
        boolean wifiConnected = NetworkInspect.isWifiConnected(appContext);
        boolean vpnActive = NetworkInspect.isVpnActive(appContext);
        String tailscaleIp = NetworkInspect.findTailscaleIp();

        BeamRunPolicy.Precondition pre = BeamRunPolicy.evaluatePreconditions(
                hasTargets, vpnActive, tailscaleIp, adbEnabled, wifiConnected);
        if (pre != BeamRunPolicy.Precondition.READY) {
            Log.i(TAG, "Skipping beam: " + pre.message);
            if (!adbEnabled) {
                BeamPrefs.setLastAdbPort(appContext, 0);
            }
            return new Outcome(false, true, "", pre.message, Collections.emptyMap());
        }

        long nsdTimeoutMs = NSD_TIMEOUT_MS;
        if (deadlineMs > 0L) {
            long remaining = deadlineMs - System.currentTimeMillis();
            // Reserve at least 3s for the parallel HTTP beam after discovery.
            nsdTimeoutMs = Math.max(500L, Math.min(NSD_TIMEOUT_MS, remaining - 3_000L));
        }
        int port = LocalAdbPortResolver.resolveLocalPort(appContext, nsdTimeoutMs);
        if (!AdbBeamPolicy.isValidAdbPort(port)) {
            long nowMs = System.currentTimeMillis();
            String msg = "Could not resolve Wireless ADB port";
            Log.w(TAG, msg);
            BeamPrefs.recordRun(appContext, nowMs, false, false, msg, "", Collections.emptyMap());
            return new Outcome(false, false, "", msg, Collections.emptyMap());
        }

        String endpoint = tailscaleIp + ":" + port;
        long nowMs = System.currentTimeMillis();
        if (BeamRunPolicy.shouldSkipRecentBeam(
                force,
                endpoint,
                BeamPrefs.getLastSuccessEndpoint(appContext),
                BeamPrefs.getLastSuccessAtMs(appContext),
                nowMs,
                BeamRunPolicy.DEFAULT_DEDUP_COOLDOWN_MS)) {
            Log.i(TAG, "Skipping duplicate beam for " + endpoint + " within cooldown");
            return new Outcome(true, true, endpoint, "Already beamed (" + endpoint + ")", Collections.emptyMap());
        }

        int connectTimeoutMs = AdbBeamClient.DEFAULT_CONNECT_TIMEOUT_MS;
        int readTimeoutMs = AdbBeamClient.DEFAULT_READ_TIMEOUT_MS;
        if (deadlineMs > 0L) {
            long remaining = Math.max(1_000L, deadlineMs - System.currentTimeMillis());
            connectTimeoutMs = (int) Math.max(500L, Math.min(1_500L, remaining / 2L));
            readTimeoutMs = (int) Math.max(500L, Math.min(3_500L, remaining - connectTimeoutMs));
        }

        AdbBeamClient.BatchSummary batch = AdbBeamClient.sendBeamBatch(
                targets, endpoint, connectTimeoutMs, readTimeoutMs, null);
        Map<String, String> statuses = new LinkedHashMap<>();
        for (AdbBeamClient.TargetResult tr : batch.results) {
            if (tr != null && tr.target != null) {
                statuses.put(tr.target.host, tr.shortStatus());
            }
        }
        long doneMs = System.currentTimeMillis();
        BeamPrefs.recordRun(
                appContext,
                doneMs,
                batch.anyOk,
                batch.anyConnected,
                batch.summaryMessage,
                endpoint,
                statuses);
        Log.i(TAG, "Beam finished endpoint=" + endpoint + " result=" + batch.summaryMessage);
        return new Outcome(batch.anyOk, false, endpoint, batch.summaryMessage, statuses);
    }

    private static void deliverCallback(Callback callback, Outcome outcome) {
        if (callback == null) {
            return;
        }
        try {
            callback.onComplete(outcome);
        } catch (RuntimeException ignored) {
        }
    }
}
