package com.epod.utilities;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * ADB-provisionable receiver for configuring or clearing the Tailscale ADB Beam target.
 */
public final class BeamConfigReceiver extends BroadcastReceiver {
    private static final String TAG = "BeamConfigReceiver";
    static final String ACTION_CONFIGURE_ADB_BEAM = "com.epod.utilities.ACTION_CONFIGURE_ADB_BEAM";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        if (!ACTION_CONFIGURE_ADB_BEAM.equals(intent.getAction())) {
            return;
        }

        if (intent.getBooleanExtra("clear", false)) {
            Prefs.clearAdbBeamConfig(context);
            Log.i(TAG, "Cleared ADB Beam config");
            QuickToggleController.onBeamConfigChanged();
            return;
        }

        String host = intent.getStringExtra("host");
        int port = intent.getIntExtra("port", AdbBeamPolicy.DEFAULT_PORT);
        String token = intent.getStringExtra("token");

        if (!AdbBeamPolicy.isConfigured(host, port, token)) {
            Log.w(TAG, "Rejected invalid ADB Beam config (hostValid="
                    + AdbBeamPolicy.isValidTargetHost(host)
                    + ", portValid=" + AdbBeamPolicy.isValidTargetPort(port)
                    + ", tokenValid=" + AdbBeamPolicy.isValidToken(token) + ")");
            return;
        }

        Prefs.setAdbBeamHost(context, host);
        Prefs.setAdbBeamPort(context, port);
        Prefs.setAdbBeamToken(context, token);
        if (intent.hasExtra("auto_beam")) {
            Prefs.setAdbAutoBeamEnabled(context, intent.getBooleanExtra("auto_beam", true));
        }

        Log.i(TAG, "Configured ADB Beam target " + host + ":" + port
                + " (token=" + AdbBeamPolicy.maskToken(token)
                + ", autoBeam=" + Prefs.isAdbAutoBeamEnabled(context) + ")");
        QuickToggleController.onBeamConfigChanged();
    }
}
