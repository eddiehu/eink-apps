package com.epod.utilities;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    private static final String NAME = "utilities_prefs";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_DELAY_SEC = "delay_sec";
    private static final String KEY_KEEP_ON_CHARGING = "keep_on_charging";
    private static final String KEY_TURNED_OFF_BY_US = "turned_off_by_us";
    private static final String KEY_LAST_EVENT = "last_event";

    private static final String KEY_BRIGHT_OFF = "bright_off";
    private static final String KEY_BRIGHT_LOW = "bright_low";
    private static final String KEY_BRIGHT_HIGH = "bright_high";
    private static final String KEY_TIMEOUT_ENABLED = "backlight_timeout_enabled";
    private static final String KEY_TIMED_OUT_BY_US = "timed_out_by_us";
    private static final String KEY_SAVED_BRIGHTNESS = "saved_brightness";
    private static final String KEY_WAKE_SHIELD_ENABLED = "wake_shield_enabled";

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    static boolean isEnabled(Context c) {
        return sp(c).getBoolean(KEY_ENABLED, true);
    }

    static void setEnabled(Context c, boolean enabled) {
        sp(c).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    static int getDelaySec(Context c) {
        return sp(c).getInt(KEY_DELAY_SEC, 15);
    }

    static void setDelaySec(Context c, int sec) {
        sp(c).edit().putInt(KEY_DELAY_SEC, sec).apply();
    }

    static boolean isKeepOnCharging(Context c) {
        return sp(c).getBoolean(KEY_KEEP_ON_CHARGING, true);
    }

    static void setKeepOnCharging(Context c, boolean keep) {
        sp(c).edit().putBoolean(KEY_KEEP_ON_CHARGING, keep).apply();
    }

    static boolean wasTurnedOffByUs(Context c) {
        return sp(c).getBoolean(KEY_TURNED_OFF_BY_US, false);
    }

    static void setTurnedOffByUs(Context c, boolean v) {
        sp(c).edit().putBoolean(KEY_TURNED_OFF_BY_US, v).apply();
    }

    static String getLastEvent(Context c) {
        return sp(c).getString(KEY_LAST_EVENT, "Ready");
    }

    static void setLastEvent(Context c, String msg) {
        sp(c).edit().putString(KEY_LAST_EVENT, msg).apply();
    }

    static int clampBrightness(int v) {
        return Math.max(1, Math.min(255, v));
    }

    static int getBrightOff(Context c) {
        return clampBrightness(sp(c).getInt(KEY_BRIGHT_OFF, 1));
    }

    static void setBrightOff(Context c, int v) {
        sp(c).edit().putInt(KEY_BRIGHT_OFF, clampBrightness(v)).apply();
    }

    static int getBrightLow(Context c) {
        return clampBrightness(sp(c).getInt(KEY_BRIGHT_LOW, 4));
    }

    static void setBrightLow(Context c, int v) {
        sp(c).edit().putInt(KEY_BRIGHT_LOW, clampBrightness(v)).apply();
    }

    static int getBrightHigh(Context c) {
        return clampBrightness(sp(c).getInt(KEY_BRIGHT_HIGH, 14));
    }

    static void setBrightHigh(Context c, int v) {
        sp(c).edit().putInt(KEY_BRIGHT_HIGH, clampBrightness(v)).apply();
    }

    static boolean isBacklightTimeoutEnabled(Context c) {
        return sp(c).getBoolean(KEY_TIMEOUT_ENABLED, true);
    }

    static void setBacklightTimeoutEnabled(Context c, boolean enabled) {
        sp(c).edit().putBoolean(KEY_TIMEOUT_ENABLED, enabled).apply();
    }

    static boolean wasTimedOutByUs(Context c) {
        return sp(c).getBoolean(KEY_TIMED_OUT_BY_US, false);
    }

    static void setTimedOutByUs(Context c, boolean v) {
        sp(c).edit().putBoolean(KEY_TIMED_OUT_BY_US, v).apply();
    }

    static int getSavedBrightness(Context c) {
        return clampBrightness(sp(c).getInt(KEY_SAVED_BRIGHTNESS, 11));
    }

    static void setSavedBrightness(Context c, int v) {
        sp(c).edit().putInt(KEY_SAVED_BRIGHTNESS, clampBrightness(v)).apply();
    }

    static boolean isWakeShieldEnabled(Context c) {
        return sp(c).getBoolean(KEY_WAKE_SHIELD_ENABLED, true);
    }

    static void setWakeShieldEnabled(Context c, boolean enabled) {
        sp(c).edit().putBoolean(KEY_WAKE_SHIELD_ENABLED, enabled).apply();
    }
}
