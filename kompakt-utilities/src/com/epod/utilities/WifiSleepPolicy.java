package com.epod.utilities;

/**
 * Pure Java 11 state-policy helpers for Wi-Fi Sleep decisions.
 */
final class WifiSleepPolicy {
    enum DisableDecision {
        SKIP_DISABLED,
        SKIP_INTERACTIVE,
        SKIP_FILE_TRANSFER,
        SKIP_CHARGING,
        DISABLE_WIFI,
    }

    private WifiSleepPolicy() {}

    static boolean shouldDisableImmediatelyOnScreenOff(boolean enabled, int delaySec) {
        return enabled && delaySec <= 0;
    }

    static boolean shouldScheduleDisableAlarmOnScreenOff(boolean enabled, int delaySec) {
        return enabled && delaySec > 0;
    }

    static boolean shouldRestoreOnScreenOn(boolean turnedOffByUs) {
        return turnedOffByUs;
    }

    static boolean shouldRestoreOnDisabled(boolean enabled, boolean turnedOffByUs) {
        return !enabled && turnedOffByUs;
    }

    static DisableDecision evaluateDisableWifi(
            boolean enabled,
            boolean isInteractive,
            boolean fileTransferRunning,
            boolean fileTransferStarting,
            boolean keepOnCharging,
            boolean isCharging) {
        if (!enabled) {
            return DisableDecision.SKIP_DISABLED;
        }
        if (isInteractive) {
            return DisableDecision.SKIP_INTERACTIVE;
        }
        if (fileTransferRunning || fileTransferStarting) {
            return DisableDecision.SKIP_FILE_TRANSFER;
        }
        if (keepOnCharging && isCharging) {
            return DisableDecision.SKIP_CHARGING;
        }
        return DisableDecision.DISABLE_WIFI;
    }
}
