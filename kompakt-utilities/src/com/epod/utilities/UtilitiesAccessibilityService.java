package com.epod.utilities;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

public class UtilitiesAccessibilityService extends AccessibilityService {
    private static final String TAG = "UtilitiesA11y";
    private static final long LONG_PRESS_MS = 350L;

    private static volatile UtilitiesAccessibilityService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private WindowManager windowManager;

    private boolean backDown = false;
    private boolean backLongPressed = false;
    private int swallowingWakeKeyCode = KeyEvent.KEYCODE_UNKNOWN;

    private View popupView;
    private View touchWatcherView;
    private View wakeShieldView;
    private BroadcastReceiver screenReceiver;

    private final Runnable backLongPressRunnable = () -> {
        if (backDown && Prefs.isQuickBrightnessEnabled(this)) {
            backLongPressed = true;
            toggleBrightnessPopup();
        }
    };

    private final Runnable backlightTimeoutRunnable = () -> {
        if (!Prefs.isBacklightTimeoutEnabled(this)) return;
        if (popupView != null) {
            scheduleBacklightTimeout();
            return;
        }
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && !pm.isInteractive()) return;

        int offVal = Prefs.getBrightOff(this);
        int cur = BrightnessHelper.get(this);
        Prefs.setSavedBrightness(this, cur);
        Prefs.setTimedOutByUs(this, true);
        if (BrightnessHelper.canWrite(this) && cur > offVal) {
            BrightnessHelper.set(this, offVal);
        }
        installWakeShield();
        Log.i(TAG, "Screen Sleep activated (brightness=" + cur + ", off=" + offVal + ")");
    };

    public static boolean isRunning() {
        return instance != null;
    }

    public static void onSettingsChanged(Context context) {
        UtilitiesAccessibilityService svc = instance;
        if (svc == null) return;
        svc.handler.post(() -> {
            if (!Prefs.isQuickBrightnessEnabled(svc)) {
                svc.handler.removeCallbacks(svc.backLongPressRunnable);
                svc.backDown = false;
                svc.backLongPressed = false;
                svc.dismissPopup();
            }
            if (Prefs.isBacklightTimeoutEnabled(svc)) {
                svc.scheduleBacklightTimeout();
            } else {
                svc.cancelBacklightTimeout();
                svc.wakeBacklightFromTimeout();
            }
        });
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        installTouchWatcher();
        registerScreenReceiver();
        wakeBacklightFromTimeout();
        scheduleBacklightTimeout();
        Log.i(TAG, "Accessibility service connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!Prefs.wasTimedOutByUs(this)) {
            scheduleBacklightTimeout();
        }
    }

    @Override
    public void onInterrupt() {
        dismissPopup();
        removeWakeShield();
    }

    @Override
    public void onDestroy() {
        instance = null;
        dismissPopup();
        removeWakeShield();
        removeTouchWatcher();
        unregisterScreenReceiver();
        cancelBacklightTimeout();
        handler.removeCallbacks(backLongPressRunnable);
        super.onDestroy();
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (event == null) return false;
        int keyCode = event.getKeyCode();
        int action = event.getAction();

        if (swallowingWakeKeyCode != KeyEvent.KEYCODE_UNKNOWN && keyCode == swallowingWakeKeyCode) {
            if (action == KeyEvent.ACTION_UP) {
                swallowingWakeKeyCode = KeyEvent.KEYCODE_UNKNOWN;
            }
            return true;
        }

        if (Prefs.wasTimedOutByUs(this)) {
            if (action == KeyEvent.ACTION_DOWN) {
                swallowingWakeKeyCode = keyCode;
                wakeBacklightFromTimeout();
                scheduleBacklightTimeout();
            }
            return true;
        }

        scheduleBacklightTimeout();

        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (!Prefs.isQuickBrightnessEnabled(this)) {
                if (popupView != null) {
                    if (action == KeyEvent.ACTION_UP) {
                        dismissPopup();
                    }
                    return true;
                }
                return false;
            }

            if (action == KeyEvent.ACTION_UP && backLongPressed) {
                handler.removeCallbacks(backLongPressRunnable);
                backDown = false;
                backLongPressed = false;
                return true;
            }

            if (popupView != null) {
                if (action == KeyEvent.ACTION_UP) {
                    dismissPopup();
                }
                return true;
            }

            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0 && !backDown) {
                    backDown = true;
                    backLongPressed = false;
                    handler.postDelayed(backLongPressRunnable, LONG_PRESS_MS);
                }
                return true;
            } else if (action == KeyEvent.ACTION_UP) {
                handler.removeCallbacks(backLongPressRunnable);
                boolean wasLong = backLongPressed;
                backDown = false;
                backLongPressed = false;
                if (!wasLong) {
                    performGlobalAction(GLOBAL_ACTION_BACK);
                }
                return true;
            }
        }
        return false;
    }

    private void wakeBacklightFromTimeout() {
        removeWakeShield();
        if (!Prefs.wasTimedOutByUs(this)) return;
        Prefs.setTimedOutByUs(this, false);
        if (BrightnessHelper.canWrite(this)) {
            int saved = Prefs.getSavedBrightness(this);
            int offVal = Prefs.getBrightOff(this);
            int cur = BrightnessHelper.get(this);
            if (saved > offVal && cur <= offVal) {
                BrightnessHelper.set(this, saved);
                Log.i(TAG, "Restored backlight on interaction: " + saved);
            }
        }
    }

    private void scheduleBacklightTimeout() {
        cancelBacklightTimeout();
        if (!Prefs.isBacklightTimeoutEnabled(this)) return;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && !pm.isInteractive()) return;
        long delayMs = Prefs.getScreenSleepDelaySec(this) * 1000L;
        handler.postDelayed(backlightTimeoutRunnable, delayMs);
    }

    private void cancelBacklightTimeout() {
        handler.removeCallbacks(backlightTimeoutRunnable);
    }

    private void installWakeShield() {
        if (windowManager == null || wakeShieldView != null) return;
        FrameLayout shield = new FrameLayout(this);
        shield.setBackgroundColor(Color.TRANSPARENT);
        shield.setOnTouchListener((v, event) -> {
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                wakeBacklightFromTimeout();
                scheduleBacklightTimeout();
            }
            return true;
        });

        LinearLayout popup = new LinearLayout(this);
        popup.setOrientation(LinearLayout.HORIZONTAL);
        popup.setGravity(Gravity.CENTER);
        popup.setPadding(dp(22), dp(16), dp(22), dp(16));

        GradientDrawable popupBg = new GradientDrawable();
        popupBg.setColor(Color.WHITE);
        popupBg.setStroke(dp(2), Color.BLACK);
        popupBg.setCornerRadius(dp(14));
        popup.setBackground(popupBg);

        ImageView lockIcon = new ImageView(this);
        lockIcon.setImageResource(R.drawable.ic_lock);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(18), dp(18));
        iconLp.rightMargin = dp(8);
        popup.addView(lockIcon, iconLp);

        TextView label = new TextView(this);
        label.setText("Tap to dismiss");
        label.setTextColor(Color.BLACK);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        popup.addView(label);

        FrameLayout.LayoutParams popupLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        popupLp.gravity = Gravity.CENTER;
        popupLp.setMargins(dp(24), 0, dp(24), 0);
        shield.addView(popup, popupLp);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
        );
        try {
            windowManager.addView(shield, lp);
            wakeShieldView = shield;
        } catch (Exception e) {
            Log.e(TAG, "Failed to install wake shield", e);
        }
    }

    private void removeWakeShield() {
        if (windowManager != null && wakeShieldView != null) {
            try {
                windowManager.removeView(wakeShieldView);
            } catch (Exception ignored) {
            }
            wakeShieldView = null;
        }
    }

    private void installTouchWatcher() {
        if (windowManager == null || touchWatcherView != null) return;
        View v = new View(this);
        v.setOnTouchListener((view, event) -> {
            if (event.getAction() == MotionEvent.ACTION_OUTSIDE || event.getAction() == MotionEvent.ACTION_DOWN) {
                if (!Prefs.wasTimedOutByUs(this)) {
                    scheduleBacklightTimeout();
                }
            }
            return false;
        });
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                1, 1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT
        );
        lp.gravity = Gravity.TOP | Gravity.START;
        try {
            windowManager.addView(v, lp);
            touchWatcherView = v;
        } catch (Exception e) {
            Log.e(TAG, "Failed to add touch watcher", e);
        }
    }

    private void removeTouchWatcher() {
        if (windowManager != null && touchWatcherView != null) {
            try {
                windowManager.removeView(touchWatcherView);
            } catch (Exception ignored) {
            }
            touchWatcherView = null;
        }
    }

    private void registerScreenReceiver() {
        if (screenReceiver != null) return;
        screenReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                String action = intent.getAction();
                if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                    dismissPopup();
                    removeWakeShield();
                    cancelBacklightTimeout();
                    swallowingWakeKeyCode = KeyEvent.KEYCODE_UNKNOWN;
                } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                    wakeBacklightFromTimeout();
                    scheduleBacklightTimeout();
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(screenReceiver, f);
    }

    private void unregisterScreenReceiver() {
        if (screenReceiver != null) {
            try {
                unregisterReceiver(screenReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            screenReceiver = null;
        }
    }

    private void toggleBrightnessPopup() {
        if (popupView != null) {
            dismissPopup();
        } else {
            showBrightnessBottomSheet();
        }
    }

    private void showBrightnessBottomSheet() {
        if (windowManager == null || popupView != null) return;
        removeWakeShield();

        int offVal = Prefs.getBrightOff(this);
        int lowVal = Prefs.getBrightLow(this);
        int medVal = Prefs.getBrightMed(this);
        int highVal = Prefs.getBrightHigh(this);
        int curVal = BrightnessHelper.get(this);

        FrameLayout backdrop = new FrameLayout(this);
        backdrop.setBackgroundColor(Color.TRANSPARENT);
        backdrop.setOnClickListener(v -> dismissPopup());

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(12), dp(14), dp(12), dp(22));

        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setColor(Color.WHITE);
        sheetBg.setStroke(dp(2), Color.BLACK);
        float r = dp(14);
        sheetBg.setCornerRadii(new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
        sheet.setBackground(sheetBg);
        sheet.setOnClickListener(v -> {});

        View handle = new View(this);
        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setColor(Color.BLACK);
        handleBg.setCornerRadius(dp(2));
        handle.setBackground(handleBg);
        LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(dp(36), dp(4));
        handleLp.gravity = Gravity.CENTER_HORIZONTAL;
        handleLp.bottomMargin = dp(10);
        sheet.addView(handle, handleLp);

        TextView header = new TextView(this);
        header.setText("Brightness");
        header.setTextColor(Color.BLACK);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        header.setTypeface(Typeface.DEFAULT_BOLD);
        header.setGravity(Gravity.CENTER);
        header.setPadding(0, 0, 0, dp(14));
        sheet.addView(header);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(makePresetButton("Off", offVal, curVal == offVal), weightParams(0, dp(6)));
        row.addView(makePresetButton("Low", lowVal, curVal == lowVal), weightParams(0, dp(6)));
        row.addView(makePresetButton("Medium", medVal, curVal == medVal), weightParams(0, dp(6)));
        row.addView(makePresetButton("High", highVal, curVal == highVal), weightParams(0, 0));
        sheet.addView(row);

        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        sheetLp.gravity = Gravity.BOTTOM;
        sheetLp.setMargins(-dp(2), 0, -dp(2), -dp(2));
        backdrop.addView(sheet, sheetLp);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
        );
        try {
            windowManager.addView(backdrop, lp);
            popupView = backdrop;
        } catch (Exception e) {
            Log.e(TAG, "Failed to show brightness bottom sheet", e);
        }
    }

    private TextView makePresetButton(String label, int level, boolean selected) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setMaxLines(1);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tv.setAutoSizeTextTypeUniformWithConfiguration(11, 16, 1, TypedValue.COMPLEX_UNIT_SP);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(4), dp(14), dp(4), dp(14));

        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(6));
        bg.setStroke(dp(2), Color.BLACK);
        if (selected) {
            bg.setColor(Color.BLACK);
            tv.setTextColor(Color.WHITE);
        } else {
            bg.setColor(Color.WHITE);
            tv.setTextColor(Color.BLACK);
        }
        tv.setBackground(bg);
        tv.setOnClickListener(v -> {
            Prefs.setTimedOutByUs(this, false);
            BrightnessHelper.set(this, level);
            dismissPopup();
            scheduleBacklightTimeout();
        });
        return tv;
    }

    private LinearLayout.LayoutParams weightParams(int leftMargin, int rightMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = leftMargin;
        lp.rightMargin = rightMargin;
        return lp;
    }

    private void dismissPopup() {
        if (windowManager != null && popupView != null) {
            try {
                windowManager.removeView(popupView);
            } catch (Exception ignored) {
            }
            popupView = null;
        }
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
