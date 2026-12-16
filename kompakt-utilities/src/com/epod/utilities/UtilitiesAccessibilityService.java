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
    private SegmentedToggle sheetTailscaleSeg;
    private TextView sheetTailscaleNaBadge;
    private SegmentedToggle sheetAdbSeg;
    private TextView sheetEndpointText;
    private LinearLayout sheetActionsRow;
    private TextView sheetBeamBtn;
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
                keyCode == KeyEvent.KEYCODE_BACK,
                keyCode == KeyEvent.KEYCODE_HOME);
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

    @SuppressWarnings("deprecation")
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
                } else if (Intent.ACTION_CLOSE_SYSTEM_DIALOGS.equals(action)) {
                    String reason = intent.getStringExtra("reason");
                    if (AccessibilityBackKeyPolicy.shouldDismissOnSystemDialogReason(reason)) {
                        dismissPopup();
                    }
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS);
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

        // Brightness section
        TextView brightnessLabel = new TextView(this);
        brightnessLabel.setText("Brightness");
        brightnessLabel.setTextColor(Color.BLACK);
        brightnessLabel.setTypeface(Typeface.DEFAULT_BOLD);
        brightnessLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        LinearLayout.LayoutParams brightLabelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brightLabelLp.bottomMargin = dp(6);
        sheet.addView(brightnessLabel, brightLabelLp);

        LinearLayout brightnessRow = new LinearLayout(this);
        brightnessRow.setOrientation(LinearLayout.HORIZONTAL);
        brightnessRow.addView(makePresetButton("Off", offVal, curVal == offVal), weightParams(0, dp(6)));
        brightnessRow.addView(makePresetButton("Low", lowVal, curVal == lowVal), weightParams(0, dp(6)));
        brightnessRow.addView(makePresetButton("Medium", medVal, curVal == medVal), weightParams(0, dp(6)));
        brightnessRow.addView(makePresetButton("High", highVal, curVal == highVal), weightParams(0, 0));
        sheet.addView(brightnessRow);

        // Tailscale row: label left + segmented [ Off | On ] (or N/A badge) right
        LinearLayout tailscaleRow = new LinearLayout(this);
        tailscaleRow.setOrientation(LinearLayout.HORIZONTAL);
        tailscaleRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tsRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tsRowLp.topMargin = dp(10);

        TextView tailscaleLabel = makeSheetRowLabel("Tailscale");
        tailscaleRow.addView(tailscaleLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        FrameLayout tailscaleControlHolder = new FrameLayout(this);
        sheetTailscaleSeg = makeSegmentedToggle(
                v -> onSheetTailscaleSet(false),
                v -> onSheetTailscaleSet(true));
        tailscaleControlHolder.addView(sheetTailscaleSeg.container, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        sheetTailscaleNaBadge = new TextView(this);
        sheetTailscaleNaBadge.setText("N/A");
        sheetTailscaleNaBadge.setTextColor(Color.BLACK);
        sheetTailscaleNaBadge.setTypeface(Typeface.DEFAULT_BOLD);
        sheetTailscaleNaBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        sheetTailscaleNaBadge.setGravity(Gravity.CENTER);
        sheetTailscaleNaBadge.setPadding(dp(14), dp(8), dp(14), dp(8));
        sheetTailscaleNaBadge.setBackground(UiKit.makeBorderBox(this, 6));
        sheetTailscaleNaBadge.setVisibility(View.GONE);
        tailscaleControlHolder.addView(sheetTailscaleNaBadge, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        tailscaleRow.addView(tailscaleControlHolder, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        sheet.addView(tailscaleRow, tsRowLp);

        // Wireless ADB row: label left + segmented [ Off | On ] right
        LinearLayout adbRow = new LinearLayout(this);
        adbRow.setOrientation(LinearLayout.HORIZONTAL);
        adbRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams adbRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        adbRowLp.topMargin = dp(8);

        TextView adbLabel = makeSheetRowLabel("Wireless ADB");
        adbRow.addView(adbLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        sheetAdbSeg = makeSegmentedToggle(
                v -> onSheetAdbSet(false),
                v -> onSheetAdbSet(true));
        adbRow.addView(sheetAdbSeg.container, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        sheet.addView(adbRow, adbRowLp);

        // IP:Port row (always visible, full-width, no truncation)
        LinearLayout endpointBox = new LinearLayout(this);
        endpointBox.setOrientation(LinearLayout.HORIZONTAL);
        endpointBox.setGravity(Gravity.CENTER_VERTICAL);
        endpointBox.setBackground(UiKit.makeBorderBox(this, 6));
        endpointBox.setPadding(dp(10), dp(8), dp(10), dp(8));

        sheetEndpointText = new TextView(this);
        sheetEndpointText.setTextColor(Color.BLACK);
        sheetEndpointText.setTypeface(Typeface.DEFAULT_BOLD);
        sheetEndpointText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        sheetEndpointText.setFontFeatureSettings("tnum");
        sheetEndpointText.setMaxLines(2);
        endpointBox.addView(sheetEndpointText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams endpointBoxLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        endpointBoxLp.topMargin = dp(10);
        sheet.addView(endpointBox, endpointBoxLp);

        // Action buttons row: [ Beam ] + [ Copy ] (visible only when endpoint is copyable)
        sheetActionsRow = new LinearLayout(this);
        sheetActionsRow.setOrientation(LinearLayout.HORIZONTAL);
        sheetActionsRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionsLp.topMargin = dp(8);

        sheetBeamBtn = makeSheetActionButton("Beam");
        sheetBeamBtn.setVisibility(View.GONE);
        sheetBeamBtn.setOnClickListener(v -> onSheetBeamClicked());
        LinearLayout.LayoutParams beamLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        beamLp.rightMargin = dp(8);
        sheetActionsRow.addView(sheetBeamBtn, beamLp);

        sheetCopyBtn = makeSheetActionButton("Copy");
        sheetCopyBtn.setOnClickListener(v -> onSheetCopyClicked());
        sheetActionsRow.addView(sheetCopyBtn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        sheet.addView(sheetActionsRow, actionsLp);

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

    private final class SegmentedToggle {
        final LinearLayout container;
        final TextView offBtn;
        final TextView onBtn;
        private final float innerRadiusPx;

        SegmentedToggle(LinearLayout container, TextView offBtn, TextView onBtn, float innerRadiusPx) {
            this.container = container;
            this.offBtn = offBtn;
            this.onBtn = onBtn;
            this.innerRadiusPx = innerRadiusPx;
        }

        void bind(boolean on) {
            GradientDrawable offBg = new GradientDrawable();
            offBg.setColor(on ? Color.WHITE : Color.BLACK);
            offBg.setCornerRadii(new float[]{
                    innerRadiusPx, innerRadiusPx, 0f, 0f, 0f, 0f, innerRadiusPx, innerRadiusPx});
            offBtn.setBackground(offBg);
            offBtn.setTextColor(on ? Color.BLACK : Color.WHITE);

            GradientDrawable onBg = new GradientDrawable();
            onBg.setColor(on ? Color.BLACK : Color.WHITE);
            onBg.setCornerRadii(new float[]{
                    0f, 0f, innerRadiusPx, innerRadiusPx, innerRadiusPx, innerRadiusPx, 0f, 0f});
            onBtn.setBackground(onBg);
            onBtn.setTextColor(on ? Color.WHITE : Color.BLACK);
        }
    }

    private TextView makeSheetRowLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.BLACK);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        tv.setMaxLines(1);
        return tv;
    }

    private TextView makeSheetActionButton(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.BLACK);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(1);
        tv.setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, TypedValue.COMPLEX_UNIT_DIP);
        tv.setPadding(dp(8), dp(8), dp(8), dp(8));
        tv.setBackground(UiKit.makeBorderBox(this, 6));
        return tv;
    }

    private SegmentedToggle makeSegmentedToggle(
            View.OnClickListener onOffClick,
            View.OnClickListener onOnClick) {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.HORIZONTAL);
        container.setGravity(Gravity.CENTER_VERTICAL);

        float outerRadius = dp(6);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(outerRadius);
        container.setBackground(bg);

        GradientDrawable fgBorder = new GradientDrawable();
        fgBorder.setColor(Color.TRANSPARENT);
        fgBorder.setStroke(dp(2), Color.BLACK);
        fgBorder.setCornerRadius(outerRadius);
        container.setForeground(fgBorder);

        TextView offBtn = new TextView(this);
        offBtn.setText("Off");
        offBtn.setTypeface(Typeface.DEFAULT_BOLD);
        offBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        offBtn.setGravity(Gravity.CENTER);
        offBtn.setMaxLines(1);
        offBtn.setPadding(0, dp(8), 0, dp(8));
        offBtn.setOnClickListener(onOffClick);
        container.addView(offBtn, new LinearLayout.LayoutParams(
                dp(56), ViewGroup.LayoutParams.WRAP_CONTENT));

        View divider = new View(this);
        divider.setBackgroundColor(Color.BLACK);
        container.addView(divider, new LinearLayout.LayoutParams(
                dp(2), ViewGroup.LayoutParams.MATCH_PARENT));

        TextView onBtn = new TextView(this);
        onBtn.setText("On");
        onBtn.setTypeface(Typeface.DEFAULT_BOLD);
        onBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        onBtn.setGravity(Gravity.CENTER);
        onBtn.setMaxLines(1);
        onBtn.setPadding(0, dp(8), 0, dp(8));
        onBtn.setOnClickListener(onOnClick);
        container.addView(onBtn, new LinearLayout.LayoutParams(
                dp(56), ViewGroup.LayoutParams.WRAP_CONTENT));

        SegmentedToggle seg = new SegmentedToggle(container, offBtn, onBtn, dp(4));
        seg.bind(false);
        return seg;
    }

    private void onSheetTailscaleSet(boolean connect) {
        scheduleBacklightTimeout();
        if (!QuickToggleController.isTailscaleInstalled(this)) {
            Toast.makeText(this, "Tailscale is not installed", Toast.LENGTH_SHORT).show();
            return;
        }
        QuickToggleController.setTailscaleConnected(this, connect);
        if (sheetMonitor != null) {
            sheetMonitor.schedulePostToggleRefreshes();
        }
    }

    private void onSheetAdbSet(boolean enabled) {
        scheduleBacklightTimeout();
        if (!QuickToggleController.hasWriteSecureSettings(this)) {
            Toast.makeText(
                    this,
                    "Run: adb shell pm grant com.epod.utilities android.permission.WRITE_SECURE_SETTINGS",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (!QuickToggleController.setWirelessAdbEnabled(this, enabled)) {
            Toast.makeText(this, "Could not toggle Wireless ADB", Toast.LENGTH_SHORT).show();
        }
        if (sheetMonitor != null) {
            sheetMonitor.schedulePostToggleRefreshes();
        }
    }

    private void onSheetBeamClicked() {
        scheduleBacklightTimeout();
        if (sheetMonitor != null) {
            sheetMonitor.triggerManualBeam();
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
        if (popupView == null || sheetTailscaleSeg == null || sheetAdbSeg == null) {
            return;
        }
        sheetState = state;
        if (!state.tailscaleInstalled) {
            sheetTailscaleSeg.container.setVisibility(View.GONE);
            if (sheetTailscaleNaBadge != null) {
                sheetTailscaleNaBadge.setVisibility(View.VISIBLE);
            }
        } else {
            if (sheetTailscaleNaBadge != null) {
                sheetTailscaleNaBadge.setVisibility(View.GONE);
            }
            sheetTailscaleSeg.container.setVisibility(View.VISIBLE);
            sheetTailscaleSeg.bind(state.tailscaleActive);
        }
        sheetAdbSeg.bind(state.adbEnabled);

        if (sheetEndpointText == null || sheetActionsRow == null || sheetBeamBtn == null || sheetCopyBtn == null) {
            return;
        }

        if (!state.adbEnabled) {
            sheetEndpointText.setText("IP:Port: Disabled");
        } else {
            String formatted = WirelessAdbPolicy.formatEndpoint(
                    state.displayIp, state.port, state.wifiConnected);
            sheetEndpointText.setText("IP:Port: " + formatted);
        }

        boolean copyable = state.adbEnabled
                && WirelessAdbPolicy.isCopyableEndpoint(state.displayIp, state.port);
        if (!copyable) {
            sheetActionsRow.setVisibility(View.GONE);
            sheetBeamBtn.setVisibility(View.GONE);
            handler.removeCallbacks(sheetCopiedResetRunnable);
            sheetCopiedFlashActive = false;
            sheetLastCopiedEndpoint = null;
            sheetCopyBtn.setText("Copy");
            return;
        }

        String endpoint = state.displayIp + ":" + state.port;
        sheetActionsRow.setVisibility(View.VISIBLE);

        boolean beamable = state.beamConfigured
                && AdbBeamPolicy.isBeamableEndpoint(state.displayIp, state.port, state.tailscaleActive);
        if (beamable) {
            sheetBeamBtn.setVisibility(View.VISIBLE);
            sheetBeamBtn.setText(formatBeamButtonLabel(state, endpoint));
        } else {
            sheetBeamBtn.setVisibility(View.GONE);
        }

        if (sheetCopiedFlashActive && !endpoint.equals(sheetLastCopiedEndpoint)) {
            handler.removeCallbacks(sheetCopiedResetRunnable);
            sheetCopiedFlashActive = false;
            sheetLastCopiedEndpoint = null;
        }
        sheetCopyBtn.setText(sheetCopiedFlashActive ? "Copied" : "Copy");
    }

    private static String formatBeamButtonLabel(
            QuickToggleController.WirelessAdbEndpointMonitor.State state, String endpoint) {
        if (state.beamStatus == QuickToggleController.WirelessAdbEndpointMonitor.BeamStatus.BEAMING) {
            return "Beaming\u2026";
        }
        if (state.beamStatus == QuickToggleController.WirelessAdbEndpointMonitor.BeamStatus.BEAMED
                && endpoint.equals(state.lastBeamedEndpoint)) {
            if (state.beamMessage != null && !state.beamMessage.isEmpty() && state.beamMessage.length() <= 16) {
                return state.beamMessage;
            }
            return "Beamed";
        }
        if (state.beamStatus == QuickToggleController.WirelessAdbEndpointMonitor.BeamStatus.FAILED) {
            return "Retry Beam";
        }
        return "Beam";
    }

    private TextView makePresetButton(String label, int level, boolean selected) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setAutoSizeTextTypeUniformWithConfiguration(
                10, 18, 1, TypedValue.COMPLEX_UNIT_DIP);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(4), dp(12), dp(4), dp(12));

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
        sheetTailscaleSeg = null;
        sheetTailscaleNaBadge = null;
        sheetAdbSeg = null;
        sheetEndpointText = null;
        sheetActionsRow = null;
        sheetBeamBtn = null;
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
