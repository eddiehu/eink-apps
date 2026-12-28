package com.epod.utilities;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.util.Collections;

/**
 * ADB-provisionable receiver for upserting, replacing, removing, or clearing Tailscale ADB Beam targets.
 */
public final class BeamConfigReceiver extends BroadcastReceiver {
    private static final String TAG = "BeamConfigReceiver";
    static final String ACTION_CONFIGURE_ADB_BEAM = "com.epod.utilities.ACTION_CONFIGURE_ADB_BEAM";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            setResultCode(Activity.RESULT_CANCELED);
            return;
        }
        if (!ACTION_CONFIGURE_ADB_BEAM.equals(intent.getAction())) {
            setResultCode(Activity.RESULT_CANCELED);
            return;
        }

        if (intent.getBooleanExtra("clear", false)) {
            Prefs.clearAdbBeamConfig(context);
            Log.i(TAG, "Cleared all ADB Beam targets");
            QuickToggleController.onBeamConfigChanged();
            setResultCode(Activity.RESULT_OK);
            return;
        }

        if (intent.getBooleanExtra("remove", false)) {
            String host = intent.getStringExtra("host");
            if (!AdbBeamPolicy.isValidTargetHost(host)) {
                Log.w(TAG, "Rejected ADB Beam target removal: invalid host");
                setResultCode(Activity.RESULT_CANCELED);
                return;
            }
            Prefs.removeAdbBeamTarget(context, host);
            Log.i(TAG, "Removed ADB Beam target " + host
                    + " (remaining=" + Prefs.getAdbBeamTargets(context).size() + ")");
            QuickToggleController.onBeamConfigChanged();
            setResultCode(Activity.RESULT_OK);
            return;
        }

        String host = intent.getStringExtra("host");
        int port = intent.getIntExtra("port", AdbBeamPolicy.DEFAULT_PORT);
        String token = intent.getStringExtra("token");
        String label = intent.getStringExtra("label");
        boolean replace = intent.getBooleanExtra("replace", false);

        AdbBeamPolicy.Target target = new AdbBeamPolicy.Target(label, host, port, token);
        if (!target.isValid()) {
            Log.w(TAG, "Rejected invalid ADB Beam config (hostValid="
                    + AdbBeamPolicy.isValidTargetHost(host)
                    + ", portValid=" + AdbBeamPolicy.isValidTargetPort(port)
                    + ", tokenValid=" + AdbBeamPolicy.isValidToken(token) + ")");
            setResultCode(Activity.RESULT_CANCELED);
            return;
        }

        if (replace) {
            Prefs.setAdbBeamTargets(context, Collections.singletonList(target));
        } else if (!Prefs.upsertAdbBeamTarget(context, target)) {
            Log.w(TAG, "Rejected ADB Beam target " + target.host + ": max targets ("
                    + AdbBeamPolicy.MAX_TARGETS + ") reached");
            setResultCode(Activity.RESULT_CANCELED);
            return;
        }

        if (intent.hasExtra("auto_beam")) {
            Prefs.setAdbAutoBeamEnabled(context, intent.getBooleanExtra("auto_beam", true));
        }

        Log.i(TAG, "Configured ADB Beam target " + target.displayName() + " (" + target.hostPort()
                + ", token=" + AdbBeamPolicy.maskToken(target.token)
                + ", totalTargets=" + Prefs.getAdbBeamTargets(context).size()
                + ", autoBeam=" + Prefs.isAdbAutoBeamEnabled(context) + ")");
        QuickToggleController.onBeamConfigChanged();
        setResultCode(Activity.RESULT_OK);
    }
}
