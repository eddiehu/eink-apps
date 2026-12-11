package com.epod.utilities;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class DisableWifiReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        WifiSleepService.disableWifiNow(context);
    }
}
