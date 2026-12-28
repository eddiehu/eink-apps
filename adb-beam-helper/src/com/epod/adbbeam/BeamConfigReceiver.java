package com.epod.adbbeam;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.epod.utilities.AdbBeamPolicy;

import java.util.Collections;

/**
 * DUMP-permission-guarded ADB provisioning receiver matching scripts/setup-adb-beam.sh.
 */
public final class BeamConfigReceiver extends BroadcastReceiver {
    private static final String TAG = "BeamConfigReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            setResultCode(Activity.RESULT_CANCELED);
            return;
        }
        if (!BeamRunPolicy.ACTION_CONFIGURE_ADB_BEAM.equals(intent.getAction())) {
            setResultCode(Activity.RESULT_CANCELED);
            return;
        }

        if (intent.getBooleanExtra("clear", false)) {
            BeamPrefs.clearTargets(context);
            Log.i(TAG, "Cleared all ADB Beam targets");
            BeamRunner.notifyStateChanged(context);
            setResultCode(Activity.RESULT_OK);
            return;
        }

        if (intent.getBooleanExtra("remove", false)) {
            String host = intent.getStringExtra("host");
            if (!AdbBeamPolicy.isValidTargetHost(host)) {
                Log.w(TAG, "Rejected target removal: invalid host");
                setResultCode(Activity.RESULT_CANCELED);
                return;
            }
            BeamPrefs.removeTarget(context, host);
            Log.i(TAG, "Removed ADB Beam target " + host
                    + " (remaining=" + BeamPrefs.getTargets(context).size() + ")");
            BeamRunner.notifyStateChanged(context);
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
            Log.w(TAG, "Rejected invalid ADB Beam target (hostValid="
                    + AdbBeamPolicy.isValidTargetHost(host)
                    + ", portValid=" + AdbBeamPolicy.isValidTargetPort(port)
                    + ", tokenValid=" + AdbBeamPolicy.isValidToken(token) + ")");
            setResultCode(Activity.RESULT_CANCELED);
            return;
        }

        if (replace) {
            BeamPrefs.setTargets(context, Collections.singletonList(target));
        } else if (!BeamPrefs.upsertTarget(context, target)) {
            Log.w(TAG, "Rejected ADB Beam target " + target.host + ": max targets ("
                    + AdbBeamPolicy.MAX_TARGETS + ") reached");
            setResultCode(Activity.RESULT_CANCELED);
            return;
        }

        Log.i(TAG, "Configured ADB Beam target " + target.displayName() + " (" + target.hostPort()
                + ", token=" + AdbBeamPolicy.maskToken(target.token)
                + ", totalTargets=" + BeamPrefs.getTargets(context).size() + ")");
        BeamRunner.notifyStateChanged(context);
        setResultCode(Activity.RESULT_OK);
    }
}
