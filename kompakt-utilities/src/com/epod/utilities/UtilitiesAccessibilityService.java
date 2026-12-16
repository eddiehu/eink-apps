package com.epod.utilities;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.text.TextUtils;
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
import android.widget.Toast;

public class UtilitiesAccessibilityService extends AccessibilityService {
    private static final String TAG = "UtilitiesA11y";
    private static final long LONG_PRESS_MS = 350L;
    private static final long COPIED_FLASH_MS = 1500L;

    private static volatile UtilitiesAccessibilityService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private WindowManager windowManager;

    private final AccessibilityBackKeyPolicy backKeyPolicy = new AccessibilityBackKeyPolicy();

    private View popupView;
    private View touchWatcherView;
    private View wakeShieldView;
    private BroadcastReceiver screenReceiver;

    private QuickToggleController.WirelessAdbEndpointMonitor sheetMonitor;
    private QuickToggleController.WirelessAdbEndpointMonitor.State sheetState;
    private ToggleTile sheetTailscaleTile;
    private ToggleTile sheetAdbTile;
    private LinearLayout sheetEndpointRow;
    private TextView sheetEndpointText;
    private TextView sheetCopyBtn;
    private boolean sheetCopiedFlashActive = false;
    private String sheetLastCopiedEndpoint = null;

    private final Runnable sheetCopiedResetRunnable = () -> {
        sheetCopiedFlashActive = false;
        sheetLastCopiedEndpoint = null;
        if (sheetCopyBtn != null) {
            sheetCopyBtn.setText("Copy");
        }
    };

    private final Runnable backLongPressRunnable = () -> {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean interactive = pm == null || pm.isInteractive();
        if (backKeyPolicy.onLongPressTimeout(interactive, Prefs.isQuickSettingsEnabled(this))) {
            toggleQuickSettingsPopup();
        }
    };

    private void resetBackKeyState() {
        handler.removeCallbacks(backLongPressRunnable);
        backKeyPolicy.reset();
    }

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
            if (!Prefs.isQuickSettingsEnabled(svc)) {
                svc.handler.removeCallbacks(svc.backLongPressRunnable);
                svc.backKeyPolicy.onQuickBrightnessDisabled();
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
        resetBackKeyState();
        dismissPopup();
        removeWakeShield();
    }

    @Override
    public void onDestroy() {
        instance = null;
        resetBackKeyState();
        dismissPopup();
        removeWakeShield();
        removeTouchWatcher();
        unregisterScreenReceiver();
        cancelBacklightTimeout();
        super.onDestroy();
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (event == null) return false;
        int keyCode = event.getKeyCode();
        int action = event.getAction();
        AccessibilityBackKeyPolicy.KeyResult res = backKeyPolicy.handleKey(
                keyCode,
                action == KeyEvent.ACTION_DOWN,
                action == KeyEvent.ACTION_UP,
                event.getRepeatCount(),
                Prefs.wasTimedOutByUs(this),
                Prefs.isQuickSettingsEnabled(this),
                popupView != null,
                keyCode == KeyEvent.KEYCODE_BACK);
        if (res.wakeBacklightAndScheduleTimeout) {
            wakeBacklightFromTimeout();
            scheduleBacklightTimeout();
        } else if (res.scheduleTimeout) {
            scheduleBacklightTimeout();
        }
        if (res.cancelBackLongPressTimer) {
            handler.removeCallbacks(backLongPressRunnable);
        } else if (res.scheduleBackLongPressTimer) {
            handler.postDelayed(backLongPressRunnable, LONG_PRESS_MS);
        }
        if (res.dismissPopup) {
            dismissPopup();
        }
        if (res.performGlobalBack) {
            performGlobalAction(GLOBAL_ACTION_BACK);
        }
        return res.handled;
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

        TextView label = UiKit.makeText(this, UiKit.FONT_HEADING, true);
        label.setText("Tap to dismiss");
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
                    resetBackKeyState();
                    dismissPopup();
                    removeWakeShield();
                    cancelBacklightTimeout();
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

    private void toggleQuickSettingsPopup() {
        if (popupView != null) {
            dismissPopup();
        } else {
            showQuickSettingsBottomSheet();
        }
    }

    private void showQuickSettingsBottomSheet() {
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
        sheet.setPadding(dp(12), dp(12), dp(12), dp(16));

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
        handleLp.bottomMargin = dp(8);
        sheet.addView(handle, handleLp);

        TextView header = UiKit.makeText(this, UiKit.FONT_HEADING, true);
        header.setText("Quick Settings");
        header.setGravity(Gravity.CENTER);
        header.setPadding(0, 0, 0, dp(10));
        sheet.addView(header);

        // Row 1: 4 brightness preset buttons
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.addView(makePresetButton("Off", offVal, curVal == offVal), weightParams(0, dp(6)));
        row1.addView(makePresetButton("Low", lowVal, curVal == lowVal), weightParams(0, dp(6)));
        row1.addView(makePresetButton("Medium", medVal, curVal == medVal), weightParams(0, dp(6)));
        row1.addView(makePresetButton("High", highVal, curVal == highVal), weightParams(0, 0));
        sheet.addView(row1);

        // Row 2: 2 equal-width quick toggles (Tailscale | Wireless ADB)
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams row2Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        row2Lp.topMargin = dp(10);

        sheetTailscaleTile = makeSheetToggleTile("Tailscale");
        sheetTailscaleTile.container.setOnClickListener(v -> onSheetTailscaleClicked());
        row2.addView(sheetTailscaleTile.container, matchHeightWeightParams(0, dp(4)));

        sheetAdbTile = makeSheetToggleTile("Wireless ADB");
        sheetAdbTile.container.setOnClickListener(v -> onSheetAdbClicked());
        row2.addView(sheetAdbTile.container, matchHeightWeightParams(dp(4), 0));
        sheet.addView(row2, row2Lp);

        // Row 3: Live Wireless ADB ip:port + Copy button (visible when Wireless ADB is ON)
        sheetEndpointRow = new LinearLayout(this);
        sheetEndpointRow.setOrientation(LinearLayout.HORIZONTAL);
        sheetEndpointRow.setGravity(Gravity.CENTER_VERTICAL);
        sheetEndpointRow.setBackground(UiKit.makeBorderBox(this, 6));
        sheetEndpointRow.setPadding(dp(10), dp(6), dp(6), dp(6));

        sheetEndpointText = UiKit.makeText(this, 16, true);
        sheetEndpointText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        sheetEndpointText.setFontFeatureSettings("tnum");
        sheetEndpointText.setMaxLines(1);
        sheetEndpointText.setEllipsize(TextUtils.TruncateAt.END);
        sheetEndpointText.setAutoSizeTextTypeUniformWithConfiguration(
                10, 16, 1, TypedValue.COMPLEX_UNIT_DIP);
        LinearLayout.LayoutParams epLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        epLp.rightMargin = dp(8);
        sheetEndpointRow.addView(sheetEndpointText, epLp);

        sheetCopyBtn = UiKit.makeButton(this, UiKit.FONT_CAPTION, 6);
        sheetCopyBtn.setText("Copy");
        sheetCopyBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        sheetCopyBtn.setVisibility(View.GONE);
        sheetCopyBtn.setOnClickListener(v -> onSheetCopyClicked());
        sheetEndpointRow.addView(sheetCopyBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        sheetEndpointRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams row3Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        row3Lp.topMargin = dp(8);
        sheet.addView(sheetEndpointRow, row3Lp);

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
            sheetMonitor = new QuickToggleController.WirelessAdbEndpointMonitor(this, this::applySheetState);
            sheetMonitor.start();
        } catch (Exception e) {
            Log.e(TAG, "Failed to show quick settings bottom sheet", e);
            dismissPopup();
        }
    }

    private static final class ToggleTile {
        final LinearLayout container;
        final TextView title;
        final TextView status;

        ToggleTile(LinearLayout container, TextView title, TextView status) {
            this.container = container;
            this.title = title;
            this.status = status;
        }

        void bind(boolean active, String statusText) {
            GradientDrawable bg = (GradientDrawable) container.getBackground();
            int fg = active ? Color.WHITE : Color.BLACK;
            bg.setColor(active ? Color.BLACK : Color.WHITE);
            title.setTextColor(fg);
            status.setTextColor(fg);
            status.setText(statusText);
        }
    }

    private ToggleTile makeSheetToggleTile(String titleText) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(6), dp(8), dp(6), dp(8));
        box.setBackground(UiKit.makeBorderBox(this, 6));

        TextView title = UiKit.makeText(this, 16, true);
        title.setText(titleText);
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        title.setGravity(Gravity.CENTER);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setAutoSizeTextTypeUniformWithConfiguration(
                10, 16, 1, TypedValue.COMPLEX_UNIT_DIP);
        box.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView status = UiKit.makeText(this, 13, true);
        status.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        status.setGravity(Gravity.CENTER);
        status.setMaxLines(1);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = dp(2);
        box.addView(status, statusLp);

        return new ToggleTile(box, title, status);
    }

    private LinearLayout.LayoutParams matchHeightWeightParams(int leftMargin, int rightMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        lp.leftMargin = leftMargin;
        lp.rightMargin = rightMargin;
        return lp;
    }

    private void onSheetTailscaleClicked() {
        scheduleBacklightTimeout();
        if (!QuickToggleController.isTailscaleInstalled(this)) {
            Toast.makeText(this, "Tailscale is not installed", Toast.LENGTH_SHORT).show();
            return;
        }
        boolean currentlyActive = sheetState != null
                ? sheetState.tailscaleActive
                : QuickToggleController.isTailscaleVpnActive(this);
        QuickToggleController.setTailscaleConnected(this, !currentlyActive);
        if (sheetMonitor != null) {
            sheetMonitor.schedulePostToggleRefreshes();
        }
    }

    private void onSheetAdbClicked() {
        scheduleBacklightTimeout();
        if (!QuickToggleController.hasWriteSecureSettings(this)) {
            Toast.makeText(
                    this,
                    "Run: adb shell pm grant com.epod.utilities android.permission.WRITE_SECURE_SETTINGS",
                    Toast.LENGTH_LONG).show();
            return;
        }
        boolean currentlyEnabled = sheetState != null
                ? sheetState.adbEnabled
                : QuickToggleController.isWirelessAdbEnabled(this);
        if (!QuickToggleController.setWirelessAdbEnabled(this, !currentlyEnabled)) {
            Toast.makeText(this, "Could not toggle Wireless ADB", Toast.LENGTH_SHORT).show();
        }
        if (sheetMonitor != null) {
            sheetMonitor.schedulePostToggleRefreshes();
        }
    }

    private void onSheetCopyClicked() {
        scheduleBacklightTimeout();
        if (sheetState == null || !WirelessAdbPolicy.isCopyableEndpoint(sheetState.displayIp, sheetState.port)) {
            return;
        }
        String endpoint = sheetState.displayIp + ":" + sheetState.port;
        if (QuickToggleController.copyToClipboard(this, "Wireless ADB", endpoint)) {
            handler.removeCallbacks(sheetCopiedResetRunnable);
            sheetCopiedFlashActive = true;
            sheetLastCopiedEndpoint = endpoint;
            if (sheetCopyBtn != null) {
                sheetCopyBtn.setText("Copied");
            }
            handler.postDelayed(sheetCopiedResetRunnable, COPIED_FLASH_MS);
        }
    }

    private void applySheetState(QuickToggleController.WirelessAdbEndpointMonitor.State state) {
        if (popupView == null || sheetTailscaleTile == null || sheetAdbTile == null) {
            return;
        }
        sheetState = state;
        if (!state.tailscaleInstalled) {
            sheetTailscaleTile.bind(false, "N/A");
        } else {
            sheetTailscaleTile.bind(state.tailscaleActive, state.tailscaleActive ? "ON" : "OFF");
        }
        sheetAdbTile.bind(state.adbEnabled, state.adbEnabled ? "ON" : "OFF");

        if (sheetEndpointRow == null || sheetEndpointText == null || sheetCopyBtn == null) {
            return;
        }
        if (state.adbEnabled) {
            sheetEndpointRow.setVisibility(View.VISIBLE);
            String formatted = WirelessAdbPolicy.formatEndpoint(
                    state.displayIp, state.port, state.wifiConnected);
            sheetEndpointText.setText(formatted);
            boolean copyable = WirelessAdbPolicy.isCopyableEndpoint(state.displayIp, state.port);
            if (!copyable || (sheetCopiedFlashActive && !formatted.equals(sheetLastCopiedEndpoint))) {
                handler.removeCallbacks(sheetCopiedResetRunnable);
                sheetCopiedFlashActive = false;
                sheetLastCopiedEndpoint = null;
            }
            sheetCopyBtn.setVisibility(copyable ? View.VISIBLE : View.GONE);
            sheetCopyBtn.setText(sheetCopiedFlashActive ? "Copied" : "Copy");
        } else {
            sheetEndpointRow.setVisibility(View.GONE);
            handler.removeCallbacks(sheetCopiedResetRunnable);
            sheetCopiedFlashActive = false;
            sheetLastCopiedEndpoint = null;
            sheetCopyBtn.setVisibility(View.GONE);
            sheetCopyBtn.setText("Copy");
        }
    }

    private TextView makePresetButton(String label, int level, boolean selected) {
        TextView tv = UiKit.makeText(this, UiKit.FONT_BUTTON, true);
        tv.setText(label);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setAutoSizeTextTypeUniformWithConfiguration(
                10, UiKit.FONT_BUTTON, 1, TypedValue.COMPLEX_UNIT_DIP);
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
        handler.removeCallbacks(sheetCopiedResetRunnable);
        sheetCopiedFlashActive = false;
        sheetLastCopiedEndpoint = null;
        if (sheetMonitor != null) {
            sheetMonitor.stop();
            sheetMonitor = null;
        }
        sheetState = null;
        sheetTailscaleTile = null;
        sheetAdbTile = null;
        sheetEndpointRow = null;
        sheetEndpointText = null;
        sheetCopyBtn = null;
        if (windowManager != null && popupView != null) {
            try {
                windowManager.removeView(popupView);
            } catch (Exception ignored) {
            }
            popupView = null;
        }
    }

    private int dp(int v) {
        return UiKit.dp(this, v);
    }
}
