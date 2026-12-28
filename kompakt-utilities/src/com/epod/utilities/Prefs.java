package com.epod.utilities;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Collections;
import java.util.List;

final class Prefs {
    private static final String NAME = "utilities_prefs";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_DELAY_SEC = "delay_sec";
    private static final String KEY_KEEP_ON_CHARGING = "keep_on_charging";
    private static final String KEY_TURNED_OFF_BY_US = "turned_off_by_us";
    private static final String KEY_LAST_EVENT = "last_event";

    private static final String KEY_QUICK_BRIGHTNESS_ENABLED = "quick_brightness_enabled";
    private static final String KEY_BRIGHT_OFF = "bright_off";
    private static final String KEY_BRIGHT_LOW = "bright_low";
    private static final String KEY_BRIGHT_MED = "bright_med";
    private static final String KEY_BRIGHT_HIGH = "bright_high";
    private static final String KEY_TIMEOUT_ENABLED = "backlight_timeout_enabled";
    private static final String KEY_SCREEN_SLEEP_DELAY_SEC = "screen_sleep_delay_sec";
    private static final String KEY_TIMED_OUT_BY_US = "timed_out_by_us";
    private static final String KEY_SAVED_BRIGHTNESS = "saved_brightness";

    static final String PIN_OFF = "off";
    static final String PIN_RANDOM = "random";
    static final String PIN_CUSTOM = "custom";

    private static final String KEY_FT_WIFI_PIN_MODE = "ft_wifi_pin_mode";
    private static final String KEY_FT_HOTSPOT_PIN_MODE = "ft_hotspot_pin_mode";
    private static final String KEY_FT_CUSTOM_PIN = "ft_custom_pin";
    private static final String KEY_FT_IDLE_TIMEOUT_MIN = "ft_idle_timeout_min";
    private static final String KEY_FT_LAST_TEXT_DROP = "ft_last_text_drop";
    private static final String KEY_NOTIF_LOG_ENABLED = "notif_log_enabled";

    private static final String KEY_ADB_BEAM_HOST = "adb_beam_host";
    private static final String KEY_ADB_BEAM_PORT = "adb_beam_port";
    private static final String KEY_ADB_BEAM_TOKEN = "adb_beam_token";
    private static final String KEY_ADB_BEAM_TARGETS = "adb_beam_targets";
    private static final String KEY_ADB_AUTO_BEAM = "adb_auto_beam_enabled";
    private static final String KEY_LAST_ADB_PORT = "last_adb_port";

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

    static boolean isQuickSettingsEnabled(Context c) {
        return sp(c).getBoolean(KEY_QUICK_BRIGHTNESS_ENABLED, true);
    }

    static void setQuickSettingsEnabled(Context c, boolean enabled) {
        sp(c).edit().putBoolean(KEY_QUICK_BRIGHTNESS_ENABLED, enabled).apply();
    }

    static boolean isQuickBrightnessEnabled(Context c) {
        return isQuickSettingsEnabled(c);
    }

    static void setQuickBrightnessEnabled(Context c, boolean enabled) {
        setQuickSettingsEnabled(c, enabled);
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

    static int getBrightMed(Context c) {
        return clampBrightness(sp(c).getInt(KEY_BRIGHT_MED, 8));
    }

    static void setBrightMed(Context c, int v) {
        sp(c).edit().putInt(KEY_BRIGHT_MED, clampBrightness(v)).apply();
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

    static int getScreenSleepDelaySec(Context c) {
        return sp(c).getInt(KEY_SCREEN_SLEEP_DELAY_SEC, 60);
    }

    static void setScreenSleepDelaySec(Context c, int sec) {
        sp(c).edit().putInt(KEY_SCREEN_SLEEP_DELAY_SEC, sec).apply();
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

    private static String normalizePinMode(String mode, String fallback) {
        if (PIN_OFF.equals(mode) || PIN_RANDOM.equals(mode) || PIN_CUSTOM.equals(mode)) {
            return mode;
        }
        return fallback;
    }

    static String getWifiPinMode(Context c) {
        return normalizePinMode(sp(c).getString(KEY_FT_WIFI_PIN_MODE, PIN_RANDOM), PIN_RANDOM);
    }

    static void setWifiPinMode(Context c, String mode) {
        sp(c).edit().putString(KEY_FT_WIFI_PIN_MODE, normalizePinMode(mode, PIN_RANDOM)).apply();
    }

    static String getHotspotPinMode(Context c) {
        return normalizePinMode(sp(c).getString(KEY_FT_HOTSPOT_PIN_MODE, PIN_OFF), PIN_OFF);
    }

    static void setHotspotPinMode(Context c, String mode) {
        sp(c).edit().putString(KEY_FT_HOTSPOT_PIN_MODE, normalizePinMode(mode, PIN_OFF)).apply();
    }

    static String sanitizePin(String pin) {
        if (pin == null || pin.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(4);
        for (int i = 0; i < pin.length() && sb.length() < 4; i++) {
            char ch = pin.charAt(i);
            if (ch >= '0' && ch <= '9') {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    static String getCustomPin(Context c) {
        return sanitizePin(sp(c).getString(KEY_FT_CUSTOM_PIN, ""));
    }

    static void setCustomPin(Context c, String pin) {
        sp(c).edit().putString(KEY_FT_CUSTOM_PIN, sanitizePin(pin)).apply();
    }

    static int getIdleTimeoutMin(Context c) {
        int val = sp(c).getInt(KEY_FT_IDLE_TIMEOUT_MIN, 15);
        if (val == 5 || val == 15 || val == 30 || val == 0) {
            return val;
        }
        return 15;
    }

    static void setIdleTimeoutMin(Context c, int min) {
        int normalized = (min == 5 || min == 15 || min == 30 || min == 0) ? min : 15;
        sp(c).edit().putInt(KEY_FT_IDLE_TIMEOUT_MIN, normalized).apply();
    }

    static String getLastTextDrop(Context c) {
        String s = sp(c).getString(KEY_FT_LAST_TEXT_DROP, "");
        return s != null ? s : "";
    }

    static void setLastTextDrop(Context c, String text) {
        sp(c).edit().putString(KEY_FT_LAST_TEXT_DROP, text != null ? text : "").apply();
    }

    static boolean isNotificationLogEnabled(Context c) {
        return sp(c).getBoolean(KEY_NOTIF_LOG_ENABLED, true);
    }

    static void setNotificationLogEnabled(Context c, boolean enabled) {
        sp(c).edit().putBoolean(KEY_NOTIF_LOG_ENABLED, enabled).apply();
    }

    static List<AdbBeamPolicy.Target> getAdbBeamTargets(Context c) {
        SharedPreferences prefs = sp(c);
        if (prefs.contains(KEY_ADB_BEAM_TARGETS)) {
            return AdbBeamPolicy.parseTargets(prefs.getString(KEY_ADB_BEAM_TARGETS, ""));
        }
        // Seamless migration from single-target prefs on upgrade.
        String legacyHost = prefs.getString(KEY_ADB_BEAM_HOST, "");
        int legacyPort = prefs.getInt(KEY_ADB_BEAM_PORT, AdbBeamPolicy.DEFAULT_PORT);
        String legacyToken = prefs.getString(KEY_ADB_BEAM_TOKEN, "");
        AdbBeamPolicy.Target legacy = new AdbBeamPolicy.Target("", legacyHost, legacyPort, legacyToken);
        if (legacy.isValid()) {
            return Collections.singletonList(legacy);
        }
        return Collections.emptyList();
    }

    static void setAdbBeamTargets(Context c, List<AdbBeamPolicy.Target> targets) {
        String serialized = AdbBeamPolicy.serializeTargets(targets);
        sp(c).edit()
                .putString(KEY_ADB_BEAM_TARGETS, serialized)
                .remove(KEY_ADB_BEAM_HOST)
                .remove(KEY_ADB_BEAM_PORT)
                .remove(KEY_ADB_BEAM_TOKEN)
                .apply();
    }

    static boolean upsertAdbBeamTarget(Context c, AdbBeamPolicy.Target target) {
        List<AdbBeamPolicy.Target> updated = AdbBeamPolicy.upsertTarget(getAdbBeamTargets(c), target);
        if (updated == null) {
            return false;
        }
        setAdbBeamTargets(c, updated);
        return true;
    }

    static boolean replaceAdbBeamTarget(Context c, String previousHost, AdbBeamPolicy.Target target) {
        List<AdbBeamPolicy.Target> updated =
                AdbBeamPolicy.replaceTarget(getAdbBeamTargets(c), previousHost, target);
        if (updated == null) {
            return false;
        }
        setAdbBeamTargets(c, updated);
        return true;
    }

    static void removeAdbBeamTarget(Context c, String host) {
        List<AdbBeamPolicy.Target> updated = AdbBeamPolicy.removeTargetByHost(getAdbBeamTargets(c), host);
        setAdbBeamTargets(c, updated);
    }

    static boolean isAdbAutoBeamEnabled(Context c) {
        return sp(c).getBoolean(KEY_ADB_AUTO_BEAM, true);
    }

    static void setAdbAutoBeamEnabled(Context c, boolean enabled) {
        sp(c).edit().putBoolean(KEY_ADB_AUTO_BEAM, enabled).apply();
    }

    static boolean isAdbBeamConfigured(Context c) {
        return AdbBeamPolicy.hasValidTargets(getAdbBeamTargets(c));
    }

    static void clearAdbBeamConfig(Context c) {
        sp(c).edit()
                .putString(KEY_ADB_BEAM_TARGETS, "")
                .remove(KEY_ADB_BEAM_HOST)
                .remove(KEY_ADB_BEAM_PORT)
                .remove(KEY_ADB_BEAM_TOKEN)
                .apply();
    }

    static int getLastAdbPort(Context c) {
        int port = sp(c).getInt(KEY_LAST_ADB_PORT, 0);
        return (port >= 1 && port <= 65535) ? port : 0;
    }

    static void setLastAdbPort(Context c, int port) {
        int normalized = (port >= 1 && port <= 65535) ? port : 0;
        sp(c).edit().putInt(KEY_LAST_ADB_PORT, normalized).apply();
    }
}
