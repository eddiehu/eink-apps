package com.epod.utilities;

/**
 * Pure Java 11 zero-dependency tests for WifiSleepPolicy and AccessibilityBackKeyPolicy.
 */
public final class ServicePolicyTest {
    private static int passed = 0;

    public static void main(String[] args) {
        testWifiSleepPolicyDecisions();
        testAccessibilityBackLongPressAndUpGuard();
        testAccessibilityHomeKeyAndSystemDialogDismiss();
        testAccessibilityScreenOffInterruptAndQuickBrightnessDisabledReset();
        testAccessibilityWakeKeySwallowAndWakeShieldTeardown();
        System.out.println("ALL " + passed + " SERVICE POLICY TESTS PASSED");
    }

    private static void testWifiSleepPolicyDecisions() {
        assertTrue(WifiSleepPolicy.shouldDisableImmediatelyOnScreenOff(true, 0), "delay 0 disables immediately");
        assertTrue(!WifiSleepPolicy.shouldDisableImmediatelyOnScreenOff(false, 0), "disabled ignores screen off");
        assertTrue(!WifiSleepPolicy.shouldDisableImmediatelyOnScreenOff(true, 15), "positive delay does not disable immediately");
        assertTrue(WifiSleepPolicy.shouldScheduleDisableAlarmOnScreenOff(true, 15), "positive delay schedules alarm");
        assertTrue(!WifiSleepPolicy.shouldScheduleDisableAlarmOnScreenOff(true, 0), "0 delay does not schedule alarm");
        assertTrue(WifiSleepPolicy.shouldRestoreOnScreenOn(true), "restores wifi on screen on when turned off by us");
        assertTrue(!WifiSleepPolicy.shouldRestoreOnScreenOn(false), "skips restore when not turned off by us");
        assertTrue(WifiSleepPolicy.shouldRestoreOnDisabled(false, true), "restores wifi when disabled");
        assertTrue(!WifiSleepPolicy.shouldRestoreOnDisabled(true, true), "does not restore when still enabled");

        // File Transfer running or starting always keeps Wi-Fi on (even if charging guard is off)
        assertEquals(
                WifiSleepPolicy.DisableDecision.SKIP_FILE_TRANSFER,
                WifiSleepPolicy.evaluateDisableWifi(true, false, true, false, false, false),
                "FileTransfer running keeps Wi-Fi on");
        assertEquals(
                WifiSleepPolicy.DisableDecision.SKIP_FILE_TRANSFER,
                WifiSleepPolicy.evaluateDisableWifi(true, false, false, true, false, false),
                "FileTransfer starting keeps Wi-Fi on");

        // Charging guard
        assertEquals(
                WifiSleepPolicy.DisableDecision.SKIP_CHARGING,
                WifiSleepPolicy.evaluateDisableWifi(true, false, false, false, true, true),
                "charging keeps Wi-Fi on when guard enabled");
        assertEquals(
                WifiSleepPolicy.DisableDecision.DISABLE_WIFI,
                WifiSleepPolicy.evaluateDisableWifi(true, false, false, false, false, true),
                "charging disables Wi-Fi when guard disabled");

        // Disabled & interactive guards
        assertEquals(
                WifiSleepPolicy.DisableDecision.SKIP_DISABLED,
                WifiSleepPolicy.evaluateDisableWifi(false, false, false, false, false, false),
                "disabled skips");
        assertEquals(
                WifiSleepPolicy.DisableDecision.SKIP_INTERACTIVE,
                WifiSleepPolicy.evaluateDisableWifi(true, true, false, false, false, false),
                "interactive screen skips");
        assertEquals(
                WifiSleepPolicy.DisableDecision.DISABLE_WIFI,
                WifiSleepPolicy.evaluateDisableWifi(true, false, false, false, true, false),
                "screen-off non-charging non-FT disables Wi-Fi");
    }

    private static void testAccessibilityBackLongPressAndUpGuard() {
        AccessibilityBackKeyPolicy policy = new AccessibilityBackKeyPolicy();
        final int keyBack = 4;

        // Short Back press -> down schedules timer, up performs global back
        AccessibilityBackKeyPolicy.KeyResult down = policy.handleKey(
                keyBack, true, false, 0, false, true, false, true);
        assertTrue(down.handled && down.scheduleBackLongPressTimer, "Back down schedules long press");
        assertTrue(policy.isBackDown() && !policy.isBackLongPressed(), "backDown set");

        AccessibilityBackKeyPolicy.KeyResult upShort = policy.handleKey(
                keyBack, false, true, 0, false, true, false, true);
        assertTrue(upShort.handled && upShort.cancelBackLongPressTimer && upShort.performGlobalBack,
                "short Back up performs global back");
        assertTrue(!upShort.dismissPopup && !policy.isBackDown(), "short tap resets state");

        // Long-press Back opens popup; subsequent ACTION_UP MUST NOT dismiss popup (backLongPressed guard)
        policy.handleKey(keyBack, true, false, 0, false, true, false, true);
        assertTrue(policy.onLongPressTimeout(true, true), "interactive long press triggers popup");
        assertTrue(policy.isBackLongPressed(), "backLongPressed armed");

        AccessibilityBackKeyPolicy.KeyResult upAfterLong = policy.handleKey(
                keyBack, false, true, 0, false, true, true, true);
        assertTrue(upAfterLong.handled && upAfterLong.cancelBackLongPressTimer, "long Back up consumed");
        assertTrue(!upAfterLong.dismissPopup && !upAfterLong.performGlobalBack,
                "long Back up does NOT dismiss popup or navigate back");
        assertTrue(!policy.isBackDown() && !policy.isBackLongPressed(), "backLongPressed cleared after up");

        // Next Back tap while popup is open DOES dismiss popup on ACTION_UP
        AccessibilityBackKeyPolicy.KeyResult nextDown = policy.handleKey(
                keyBack, true, false, 0, false, true, true, true);
        assertTrue(nextDown.handled && !nextDown.dismissPopup, "next Back down does not dismiss");
        AccessibilityBackKeyPolicy.KeyResult nextUp = policy.handleKey(
                keyBack, false, true, 0, false, true, true, true);
        assertTrue(nextUp.handled && nextUp.dismissPopup, "next Back up dismisses popup");
    }

    private static void testAccessibilityHomeKeyAndSystemDialogDismiss() {
        AccessibilityBackKeyPolicy policy = new AccessibilityBackKeyPolicy();
        final int keyHome = 3;

        // Home press while popup is visible dismisses popup without consuming the Home key
        AccessibilityBackKeyPolicy.KeyResult homeDown = policy.handleKey(
                keyHome, true, false, 0, false, true, true, false, true);
        assertTrue(!homeDown.handled && homeDown.dismissPopup && !homeDown.performGlobalBack,
                "Home down dismisses visible popup without consuming key");

        // Home press while popup is not visible passes through without dismissing
        AccessibilityBackKeyPolicy.KeyResult homeClosed = policy.handleKey(
                keyHome, true, false, 0, false, true, false, false, true);
        assertTrue(!homeClosed.handled && !homeClosed.dismissPopup,
                "Home press when popup closed does not request dismiss");

        // Home press while timed out by Screen Sleep still wakes and swallows key
        AccessibilityBackKeyPolicy.KeyResult homeWake = policy.handleKey(
                keyHome, true, false, 0, true, true, false, false, true);
        assertTrue(homeWake.handled && homeWake.wakeBacklightAndScheduleTimeout && !homeWake.dismissPopup,
                "Home press during Screen Sleep wakes backlight");

        // System dialog close broadcast reasons
        assertTrue(AccessibilityBackKeyPolicy.shouldDismissOnSystemDialogReason("homekey"),
                "homekey dismisses popup");
        assertTrue(AccessibilityBackKeyPolicy.shouldDismissOnSystemDialogReason("recentapps"),
                "recentapps dismisses popup");
        assertTrue(AccessibilityBackKeyPolicy.shouldDismissOnSystemDialogReason("gestureNav"),
                "gestureNav dismisses popup");
        assertTrue(!AccessibilityBackKeyPolicy.shouldDismissOnSystemDialogReason("lock"),
                "unrelated reason does not dismiss");
        assertTrue(!AccessibilityBackKeyPolicy.shouldDismissOnSystemDialogReason(null),
                "null reason does not dismiss");
        assertTrue(!AccessibilityBackKeyPolicy.shouldDismissOnSystemDialogReason(""),
                "empty reason does not dismiss");
    }

    private static void testAccessibilityScreenOffInterruptAndQuickBrightnessDisabledReset() {
        AccessibilityBackKeyPolicy policy = new AccessibilityBackKeyPolicy();
        final int keyBack = 4;

        // Screen off clears pending Back state even mid-long-press
        policy.handleKey(keyBack, true, false, 0, false, true, false, true);
        assertTrue(policy.isBackDown(), "backDown active");
        policy.onScreenOff();
        assertTrue(!policy.isBackDown() && !policy.isBackLongPressed(), "onScreenOff resets Back state");
        assertTrue(!policy.onLongPressTimeout(true, true), "timer firing after screen off is ignored");

        // Long-press timeout while non-interactive clears backDown and refuses popup
        policy.handleKey(keyBack, true, false, 0, false, true, false, true);
        assertTrue(!policy.onLongPressTimeout(false, true), "non-interactive screen suppresses popup");
        assertTrue(!policy.isBackDown() && !policy.isBackLongPressed(), "non-interactive resets Back state");

        // onInterrupt clears both back state and wake-key swallow
        policy.handleKey(24, true, false, 0, true, true, false, false);
        assertEquals(24, policy.getSwallowingWakeKeyCode(), "wake key captured");
        policy.onInterrupt();
        assertEquals(AccessibilityBackKeyPolicy.KEYCODE_UNKNOWN, policy.getSwallowingWakeKeyCode(),
                "onInterrupt clears swallowingWakeKeyCode");
        assertTrue(!policy.isBackDown() && !policy.isBackLongPressed(), "onInterrupt clears back state");

        // Disabling Quick Brightness clears backDown/backLongPressed
        policy.handleKey(keyBack, true, false, 0, false, true, false, true);
        policy.onQuickBrightnessDisabled();
        assertTrue(!policy.isBackDown() && !policy.isBackLongPressed(),
                "onQuickBrightnessDisabled resets back state");
    }

    private static void testAccessibilityWakeKeySwallowAndWakeShieldTeardown() {
        AccessibilityBackKeyPolicy policy = new AccessibilityBackKeyPolicy();
        final int keyVolUp = 24;

        // Timed-out screen wakes on first key down, swallows matching up, then passes next key normally
        AccessibilityBackKeyPolicy.KeyResult wakeDown = policy.handleKey(
                keyVolUp, true, false, 0, true, true, false, false);
        assertTrue(wakeDown.handled && wakeDown.wakeBacklightAndScheduleTimeout,
                "wake key down wakes backlight and swallows");
        assertEquals(keyVolUp, policy.getSwallowingWakeKeyCode(), "swallowingWakeKeyCode recorded");

        AccessibilityBackKeyPolicy.KeyResult wakeUp = policy.handleKey(
                keyVolUp, false, true, 0, false, true, false, false);
        assertTrue(wakeUp.handled, "wake key up is swallowed");
        assertEquals(AccessibilityBackKeyPolicy.KEYCODE_UNKNOWN, policy.getSwallowingWakeKeyCode(),
                "swallowingWakeKeyCode cleared on up");

        AccessibilityBackKeyPolicy.KeyResult normal = policy.handleKey(
                keyVolUp, true, false, 0, false, true, false, false);
        assertTrue(!normal.handled && normal.scheduleTimeout, "subsequent non-back key passes through");

        // Wake shield teardown triggers
        for (AccessibilityBackKeyPolicy.WakeShieldTeardownTrigger trigger :
                AccessibilityBackKeyPolicy.WakeShieldTeardownTrigger.values()) {
            assertTrue(AccessibilityBackKeyPolicy.shouldRemoveWakeShield(trigger),
                    "wake shield tears down on " + trigger);
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Assertion failed: " + msg);
        }
        passed++;
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("Assertion failed (" + msg + "): expected=" + expected + " actual=" + actual);
        }
        passed++;
    }
}
