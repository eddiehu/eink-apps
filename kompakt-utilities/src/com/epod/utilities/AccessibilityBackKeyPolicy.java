package com.epod.utilities;

/**
 * Pure Java 11 Back-key long-press, wake-key swallow, and wake-shield teardown policy.
 */
final class AccessibilityBackKeyPolicy {
    static final int KEYCODE_UNKNOWN = 0;

    enum WakeShieldTeardownTrigger {
        SCREEN_OFF,
        POPUP_OPEN,
        TIMEOUT_DISABLED,
        SERVICE_STOP_OR_INTERRUPT,
    }

    static final class KeyResult {
        final boolean handled;
        final boolean wakeBacklightAndScheduleTimeout;
        final boolean scheduleTimeout;
        final boolean scheduleBackLongPressTimer;
        final boolean cancelBackLongPressTimer;
        final boolean dismissPopup;
        final boolean performGlobalBack;

        KeyResult(
                boolean handled,
                boolean wakeBacklightAndScheduleTimeout,
                boolean scheduleTimeout,
                boolean scheduleBackLongPressTimer,
                boolean cancelBackLongPressTimer,
                boolean dismissPopup,
                boolean performGlobalBack) {
            this.handled = handled;
            this.wakeBacklightAndScheduleTimeout = wakeBacklightAndScheduleTimeout;
            this.scheduleTimeout = scheduleTimeout;
            this.scheduleBackLongPressTimer = scheduleBackLongPressTimer;
            this.cancelBackLongPressTimer = cancelBackLongPressTimer;
            this.dismissPopup = dismissPopup;
            this.performGlobalBack = performGlobalBack;
        }
    }

    private boolean backDown = false;
    private boolean backLongPressed = false;
    private int swallowingWakeKeyCode = KEYCODE_UNKNOWN;

    boolean isBackDown() {
        return backDown;
    }

    boolean isBackLongPressed() {
        return backLongPressed;
    }

    int getSwallowingWakeKeyCode() {
        return swallowingWakeKeyCode;
    }

    void reset() {
        backDown = false;
        backLongPressed = false;
        swallowingWakeKeyCode = KEYCODE_UNKNOWN;
    }

    void onScreenOff() {
        reset();
    }

    void onInterrupt() {
        reset();
    }

    void onQuickBrightnessDisabled() {
        backDown = false;
        backLongPressed = false;
    }

    boolean onLongPressTimeout(boolean isInteractive, boolean quickBrightnessEnabled) {
        if (!isInteractive) {
            backDown = false;
            backLongPressed = false;
            return false;
        }
        if (backDown && quickBrightnessEnabled) {
            backLongPressed = true;
            return true;
        }
        return false;
    }

    static boolean shouldRemoveWakeShield(WakeShieldTeardownTrigger trigger) {
        return trigger != null;
    }

    static boolean shouldDismissOnSystemDialogReason(String reason) {
        return "homekey".equals(reason)
                || "recentapps".equals(reason)
                || "gestureNav".equals(reason);
    }

    KeyResult handleKey(
            int keyCode,
            boolean isActionDown,
            boolean isActionUp,
            int repeatCount,
            boolean timedOutByUs,
            boolean quickBrightnessEnabled,
            boolean isPopupVisible,
            boolean isBackKey) {
        return handleKey(
                keyCode,
                isActionDown,
                isActionUp,
                repeatCount,
                timedOutByUs,
                quickBrightnessEnabled,
                isPopupVisible,
                isBackKey,
                false);
    }

    KeyResult handleKey(
            int keyCode,
            boolean isActionDown,
            boolean isActionUp,
            int repeatCount,
            boolean timedOutByUs,
            boolean quickBrightnessEnabled,
            boolean isPopupVisible,
            boolean isBackKey,
            boolean isHomeKey) {
        if (swallowingWakeKeyCode != KEYCODE_UNKNOWN && keyCode == swallowingWakeKeyCode) {
            if (isActionUp) {
                swallowingWakeKeyCode = KEYCODE_UNKNOWN;
            }
            return new KeyResult(true, false, false, false, false, false, false);
        }

        if (timedOutByUs) {
            if (isActionDown) {
                swallowingWakeKeyCode = keyCode;
            }
            return new KeyResult(true, isActionDown, false, false, false, false, false);
        }

        if (!isBackKey) {
            boolean dismiss = isHomeKey && isPopupVisible && (isActionDown || isActionUp);
            return new KeyResult(false, false, true, false, false, dismiss, false);
        }

        if (!quickBrightnessEnabled) {
            if (isPopupVisible) {
                return new KeyResult(true, false, true, false, false, isActionUp, false);
            }
            return new KeyResult(false, false, true, false, false, false, false);
        }

        if (isActionUp && backLongPressed) {
            backDown = false;
            backLongPressed = false;
            return new KeyResult(true, false, true, false, true, false, false);
        }

        if (isPopupVisible) {
            return new KeyResult(true, false, true, false, false, isActionUp, false);
        }

        if (isActionDown) {
            boolean startTimer = repeatCount == 0 && !backDown;
            if (startTimer) {
                backDown = true;
                backLongPressed = false;
            }
            return new KeyResult(true, false, true, startTimer, false, false, false);
        }

        if (isActionUp) {
            boolean wasLong = backLongPressed;
            backDown = false;
            backLongPressed = false;
            return new KeyResult(true, false, true, false, true, false, !wasLong);
        }

        return new KeyResult(false, false, true, false, false, false, false);
    }
}
