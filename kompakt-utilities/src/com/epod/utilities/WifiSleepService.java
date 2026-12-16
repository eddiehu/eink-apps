package com.epod.utilities;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class WifiSleepService extends Service {
    private static final String TAG = "WifiSleep";
    private static final String CHANNEL_ID = "utilities_channel";
    private static final int NOTIF_ID = 1001;
    private static final int ALARM_REQ_CODE = 2001;

    private BroadcastReceiver screenReceiver;

    public static void syncState(Context context) {
        Context app = context.getApplicationContext();
        if (Prefs.isEnabled(app)) {
            app.startForegroundService(new Intent(app, WifiSleepService.class));
        } else {
            cancelDisableAlarm(app);
            if (WifiSleepPolicy.shouldRestoreOnDisabled(false, Prefs.wasTurnedOffByUs(app))) {
                restoreWifiIfNeeded(app, "Disabled app");
            }
            app.stopService(new Intent(app, WifiSleepService.class));
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        startForeground(NOTIF_ID, buildNotification());

        screenReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || intent.getAction() == null) return;
                String action = intent.getAction();
                if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                    onScreenOff(context);
                } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                    onScreenOn(context);
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(screenReceiver, filter);
        Log.i(TAG, "Service started");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!Prefs.isEnabled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (screenReceiver != null) {
            try {
                unregisterReceiver(screenReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            screenReceiver = null;
        }
        cancelDisableAlarm(this);
        Log.i(TAG, "Service stopped");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void onScreenOff(Context context) {
        boolean enabled = Prefs.isEnabled(context);
        int delaySec = Prefs.getDelaySec(context);
        if (WifiSleepPolicy.shouldDisableImmediatelyOnScreenOff(enabled, delaySec)) {
            disableWifiNow(context);
        } else if (WifiSleepPolicy.shouldScheduleDisableAlarmOnScreenOff(enabled, delaySec)) {
            scheduleDisableAlarm(context, delaySec * 1000L);
        }
    }

    private void onScreenOn(Context context) {
        cancelDisableAlarm(context);
        if (WifiSleepPolicy.shouldRestoreOnScreenOn(Prefs.wasTurnedOffByUs(context))) {
            restoreWifiIfNeeded(context, "Screen on");
        }
    }

    static void scheduleDisableAlarm(Context context, long delayMs) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        long triggerAt = SystemClock.elapsedRealtime() + delayMs;
        am.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAt,
                disablePendingIntent(context)
        );
    }

    static void cancelDisableAlarm(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am != null) {
            am.cancel(disablePendingIntent(context));
        }
    }

    private static PendingIntent disablePendingIntent(Context context) {
        Intent i = new Intent(context.getApplicationContext(), DisableWifiReceiver.class);
        return PendingIntent.getBroadcast(
                context.getApplicationContext(),
                ALARM_REQ_CODE,
                i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    @SuppressWarnings("deprecation")
    static void disableWifiNow(Context context) {
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        boolean interactive = pm != null && pm.isInteractive();
        WifiSleepPolicy.DisableDecision decision = WifiSleepPolicy.evaluateDisableWifi(
                Prefs.isEnabled(context),
                interactive,
                FileTransferService.isRunning(),
                FileTransferService.isStarting(),
                Prefs.isKeepOnCharging(context),
                isCharging(context));
        switch (decision) {
            case SKIP_DISABLED:
            case SKIP_INTERACTIVE:
                return;
            case SKIP_FILE_TRANSFER:
                Prefs.setLastEvent(context, stamp("Kept Wi-Fi on (File Transfer)"));
                return;
            case SKIP_CHARGING:
                Prefs.setLastEvent(context, stamp("Kept Wi-Fi on (charging)"));
                return;
            case DISABLE_WIFI:
                break;
        }
        WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null) return;
        int state = wm.getWifiState();
        if (state == WifiManager.WIFI_STATE_ENABLED || state == WifiManager.WIFI_STATE_ENABLING) {
            boolean ok = wm.setWifiEnabled(false);
            if (ok) {
                Prefs.setTurnedOffByUs(context, true);
                Prefs.setLastEvent(context, stamp("Wi-Fi OFF (screen off)"));
                Log.i(TAG, "Turned Wi-Fi OFF");
            } else {
                Prefs.setLastEvent(context, stamp("Wi-Fi OFF failed"));
                Log.w(TAG, "setWifiEnabled(false) returned false");
            }
        }
    }

    @SuppressWarnings("deprecation")
    static void restoreWifiIfNeeded(Context context, String reason) {
        Prefs.setTurnedOffByUs(context, false);
        WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null) return;
        int state = wm.getWifiState();
        if (state == WifiManager.WIFI_STATE_DISABLED || state == WifiManager.WIFI_STATE_DISABLING) {
            boolean ok = wm.setWifiEnabled(true);
            Prefs.setLastEvent(context, stamp(ok ? "Wi-Fi ON (" + reason + ")" : "Wi-Fi ON failed"));
            Log.i(TAG, "Restored Wi-Fi ON (" + reason + "): " + ok);
        }
    }

    private static boolean isCharging(Context context) {
        Intent battery = context.getApplicationContext()
                .registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery == null) return false;
        int plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        return plugged != 0;
    }

    private static String stamp(String msg) {
        String t = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        return t + " — " + msg;
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "Utilities",
                    NotificationManager.IMPORTANCE_MIN
            );
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        PendingIntent contentIntent = PendingIntent.getActivity(
                this,
                0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("Utilities active")
                .setContentText("Wi-Fi sleep & backlight utilities running")
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .build();
    }
}
