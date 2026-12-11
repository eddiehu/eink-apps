package com.epod.utilities;

import android.content.Context;
import android.provider.Settings;
import android.util.Log;

final class BrightnessHelper {
    private static final String TAG = "Utilities";

    static boolean canWrite(Context c) {
        return Settings.System.canWrite(c);
    }

    static int get(Context c) {
        try {
            return Prefs.clampBrightness(
                    Settings.System.getInt(c.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS)
            );
        } catch (Settings.SettingNotFoundException e) {
            return 11;
        }
    }

    static boolean set(Context c, int value) {
        if (!canWrite(c)) {
            Log.w(TAG, "WRITE_SETTINGS not granted");
            return false;
        }
        int clamped = Prefs.clampBrightness(value);
        try {
            Settings.System.putInt(
                    c.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            );
            return Settings.System.putInt(
                    c.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS,
                    clamped
            );
        } catch (SecurityException e) {
            Log.e(TAG, "Failed to set brightness", e);
            return false;
        }
    }
}
