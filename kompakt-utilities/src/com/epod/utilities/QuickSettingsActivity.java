package com.epod.utilities;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Stage 2 config screen for Quick Settings (Quick Toggles + Brightness Presets).
 */
public class QuickSettingsActivity extends Activity {
    private static final int MAX_PROGRESS = 100;
    private static final long COPIED_FLASH_MS = 1500L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private TextView statusView;
    private TextView permWriteBtn;
    private TextView permA11yBtn;
    private TextView permSecureBtn;
    private TextView quickSettingsBtn;
    private TextView tailscaleBtn;
    private TextView wirelessAdbBtn;
    private LinearLayout endpointRow;
    private TextView endpointView;
    private TextView copyBtn;

    private PresetSliderRow offRow;
    private PresetSliderRow lowRow;
    private PresetSliderRow medRow;
    private PresetSliderRow highRow;

    private QuickToggleController.WirelessAdbEndpointMonitor monitor;
    private QuickToggleController.WirelessAdbEndpointMonitor.State latestState;
    private boolean copiedFlashActive = false;
    private String lastCopiedEndpoint = null;

    private final Runnable copiedResetRunnable = () -> {
        copiedFlashActive = false;
        lastCopiedEndpoint = null;
        if (copyBtn != null) {
            copyBtn.setText("Copy");
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
        monitor = new QuickToggleController.WirelessAdbEndpointMonitor(this, this::onMonitorStateChanged);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStaticControls();
        if (monitor != null) {
            monitor.start();
        }
    }

    @Override
    protected void onPause() {
        mainHandler.removeCallbacks(copiedResetRunnable);
        copiedFlashActive = false;
        lastCopiedEndpoint = null;
        if (copyBtn != null) {
            copyBtn.setText("Copy");
        }
        if (monitor != null) {
            monitor.stop();
        }
        super.onPause();
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        scroll.setFillViewport(true);

        int pad = UiKit.dp(this, 16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setPadding(pad, UiKit.dp(this, 14), pad, UiKit.dp(this, 16));

        root.addView(UiKit.makeTopBar(this, "Quick Settings"));

        statusView = UiKit.makeText(this, UiKit.FONT_BODY, false);
        statusView.setFontFeatureSettings("tnum");
        statusView.setPadding(0, UiKit.dp(this, 8), 0, UiKit.dp(this, 6));
        root.addView(statusView);

        TextView hintView = UiKit.makeText(this, UiKit.FONT_BODY, false);
        hintView.setText("Long-press physical Back (~350 ms) anywhere to open the Quick Settings sheet (brightness, Tailscale, Wireless ADB).");
        hintView.setPadding(0, 0, 0, UiKit.dp(this, 10));
        root.addView(hintView);

        permWriteBtn = UiKit.makeWriteSettingsButton(this);
        root.addView(permWriteBtn, UiKit.btnParams(this, 8));

        permA11yBtn = UiKit.makeA11ySettingsButton(this);
        root.addView(permA11yBtn, UiKit.btnParams(this, 8));

        permSecureBtn = UiKit.makeButton(this, UiKit.FONT_BUTTON, 8);
        permSecureBtn.setText("Grant Wireless ADB Permission");
        permSecureBtn.setOnClickListener(v -> {
            Toast.makeText(
                    this,
                    "Run: adb shell pm grant com.epod.utilities android.permission.WRITE_SECURE_SETTINGS",
                    Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
            } catch (RuntimeException ignored) {
            }
        });
        root.addView(permSecureBtn, UiKit.btnParams(this, 10));

        quickSettingsBtn = UiKit.makeButton(this, UiKit.FONT_BUTTON, 10);
        quickSettingsBtn.setOnClickListener(v -> {
            Prefs.setQuickSettingsEnabled(this, !Prefs.isQuickSettingsEnabled(this));
            UtilitiesAccessibilityService.onSettingsChanged(this);
            refreshStaticControls();
        });
        root.addView(quickSettingsBtn, UiKit.btnParams(this, 8));

        // Quick Toggles Section
        root.addView(UiKit.makeSectionHeader(this, "Quick Toggles"));

        tailscaleBtn = UiKit.makeButton(this, UiKit.FONT_BUTTON, 10);
        tailscaleBtn.setOnClickListener(v -> onTailscaleClicked());
        root.addView(tailscaleBtn, UiKit.btnParams(this, 8));

        wirelessAdbBtn = UiKit.makeButton(this, UiKit.FONT_BUTTON, 10);
        wirelessAdbBtn.setOnClickListener(v -> onWirelessAdbClicked());
        root.addView(wirelessAdbBtn, UiKit.btnParams(this, 8));

        endpointRow = new LinearLayout(this);
        endpointRow.setOrientation(LinearLayout.HORIZONTAL);
        endpointRow.setGravity(Gravity.CENTER_VERTICAL);
        endpointRow.setBackground(UiKit.makeBorderBox(this, 6));
        endpointRow.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 8), UiKit.dp(this, 8), UiKit.dp(this, 8));

        endpointView = UiKit.makeText(this, 16, true);
        endpointView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        endpointView.setFontFeatureSettings("tnum");
        endpointView.setMaxLines(1);
        endpointView.setEllipsize(TextUtils.TruncateAt.END);
        endpointView.setAutoSizeTextTypeUniformWithConfiguration(10, 16, 1, TypedValue.COMPLEX_UNIT_DIP);
        LinearLayout.LayoutParams epLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        epLp.rightMargin = UiKit.dp(this, 8);
        endpointRow.addView(endpointView, epLp);

        copyBtn = UiKit.makeButton(this, UiKit.FONT_CAPTION, 6);
        copyBtn.setText("Copy");
        copyBtn.setPadding(UiKit.dp(this, 14), UiKit.dp(this, 6), UiKit.dp(this, 14), UiKit.dp(this, 6));
        copyBtn.setVisibility(View.GONE);
        copyBtn.setOnClickListener(v -> onCopyClicked());
        endpointRow.addView(copyBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        endpointRow.setVisibility(View.GONE);
        root.addView(endpointRow, UiKit.btnParams(this, 8));

        // Brightness Presets Section
        root.addView(UiKit.makeSectionHeader(this, "Brightness Presets"));

        offRow = addPresetRow(root, "Off", v -> Prefs.setBrightOff(this, v));
        lowRow = addPresetRow(root, "Low", v -> Prefs.setBrightLow(this, v));
        medRow = addPresetRow(root, "Medium", v -> Prefs.setBrightMed(this, v));
        highRow = addPresetRow(root, "High", v -> Prefs.setBrightHigh(this, v));

        scroll.addView(root);
        return scroll;
    }

    private void onTailscaleClicked() {
        boolean installed = QuickToggleController.isTailscaleInstalled(this);
        if (!installed) {
            Toast.makeText(this, "Tailscale is not installed", Toast.LENGTH_SHORT).show();
            return;
        }
        boolean currentlyActive = latestState != null
                ? latestState.tailscaleActive
                : QuickToggleController.isTailscaleVpnActive(this);
        QuickToggleController.setTailscaleConnected(this, !currentlyActive);
        if (monitor != null) {
            monitor.schedulePostToggleRefreshes();
        }
    }

    private void onWirelessAdbClicked() {
        if (!QuickToggleController.hasWriteSecureSettings(this)) {
            Toast.makeText(
                    this,
                    "Run: adb shell pm grant com.epod.utilities android.permission.WRITE_SECURE_SETTINGS",
                    Toast.LENGTH_LONG).show();
            refreshStaticControls();
            return;
        }
        boolean currentlyEnabled = latestState != null
                ? latestState.adbEnabled
                : QuickToggleController.isWirelessAdbEnabled(this);
        if (!QuickToggleController.setWirelessAdbEnabled(this, !currentlyEnabled)) {
            Toast.makeText(this, "Could not toggle Wireless ADB", Toast.LENGTH_SHORT).show();
        }
        if (monitor != null) {
            monitor.schedulePostToggleRefreshes();
        }
    }

    private void onCopyClicked() {
        if (latestState == null || !WirelessAdbPolicy.isCopyableEndpoint(latestState.displayIp, latestState.port)) {
            return;
        }
        String endpoint = latestState.displayIp + ":" + latestState.port;
        if (QuickToggleController.copyToClipboard(this, "Wireless ADB", endpoint)) {
            mainHandler.removeCallbacks(copiedResetRunnable);
            copiedFlashActive = true;
            lastCopiedEndpoint = endpoint;
            copyBtn.setText("Copied");
            mainHandler.postDelayed(copiedResetRunnable, COPIED_FLASH_MS);
        }
    }

    private void onMonitorStateChanged(QuickToggleController.WirelessAdbEndpointMonitor.State state) {
        latestState = state;
        updateStatusAndToggles(state);
    }

    private void refreshStaticControls() {
        UiKit.refreshPermissionButtons(this, permWriteBtn, permA11yBtn);
        permSecureBtn.setVisibility(QuickToggleController.hasWriteSecureSettings(this) ? View.GONE : View.VISIBLE);

        UiKit.styleToggle(quickSettingsBtn, Prefs.isQuickSettingsEnabled(this),
                "Quick Settings Sheet: ON",
                "Quick Settings Sheet: OFF");

        offRow.bind(Prefs.getBrightOff(this));
        lowRow.bind(Prefs.getBrightLow(this));
        medRow.bind(Prefs.getBrightMed(this));
        highRow.bind(Prefs.getBrightHigh(this));

        boolean tsInstalled = QuickToggleController.isTailscaleInstalled(this);
        boolean tsActive = tsInstalled && QuickToggleController.isTailscaleVpnActive(this);
        boolean adbOn = QuickToggleController.isWirelessAdbEnabled(this);
        boolean hasPerm = QuickToggleController.hasWriteSecureSettings(this);
        boolean wifi = QuickToggleController.isWifiConnected(this);
        updateStatusAndToggles(new QuickToggleController.WirelessAdbEndpointMonitor.State(
                tsInstalled,
                tsActive,
                adbOn,
                hasPerm,
                wifi,
                latestState != null ? latestState.displayIp : null,
                latestState != null ? latestState.port : 0));
    }

    private void updateStatusAndToggles(QuickToggleController.WirelessAdbEndpointMonitor.State state) {
        int curBright = BrightnessHelper.get(this);
        statusView.setText("Brightness: " + curBright + "/255"
                + " • Tailscale: " + (state.tailscaleActive ? "ON" : "OFF")
                + " • ADB: " + (state.adbEnabled ? "ON" : "OFF"));

        permSecureBtn.setVisibility(state.hasSecurePerm ? View.GONE : View.VISIBLE);

        if (!state.tailscaleInstalled) {
            UiKit.styleToggle(tailscaleBtn, false, "Tailscale: ON", "Tailscale: Not Installed");
        } else {
            UiKit.styleToggle(tailscaleBtn, state.tailscaleActive, "Tailscale: ON", "Tailscale: OFF");
        }

        UiKit.styleToggle(wirelessAdbBtn, state.adbEnabled, "Wireless ADB: ON", "Wireless ADB: OFF");

        if (state.adbEnabled) {
            endpointRow.setVisibility(View.VISIBLE);
            String formatted = WirelessAdbPolicy.formatEndpoint(
                    state.displayIp, state.port, state.wifiConnected);
            endpointView.setText(formatted);
            boolean copyable = WirelessAdbPolicy.isCopyableEndpoint(state.displayIp, state.port);
            if (!copyable || (copiedFlashActive && !formatted.equals(lastCopiedEndpoint))) {
                mainHandler.removeCallbacks(copiedResetRunnable);
                copiedFlashActive = false;
                lastCopiedEndpoint = null;
            }
            copyBtn.setVisibility(copyable ? View.VISIBLE : View.GONE);
            copyBtn.setText(copiedFlashActive ? "Copied" : "Copy");
        } else {
            endpointRow.setVisibility(View.GONE);
            mainHandler.removeCallbacks(copiedResetRunnable);
            copiedFlashActive = false;
            lastCopiedEndpoint = null;
            copyBtn.setVisibility(View.GONE);
            copyBtn.setText("Copy");
        }
    }

    private interface IntSetter {
        void set(int v);
    }

    private PresetSliderRow addPresetRow(LinearLayout parent, String labelText, IntSetter setter) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView label = UiKit.makeText(this, UiKit.FONT_BODY, true);
        label.setText(labelText);
        header.addView(label, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView valueView = UiKit.makeText(this, UiKit.FONT_BODY, true);
        valueView.setGravity(Gravity.END);
        valueView.setFontFeatureSettings("tnum");
        header.addView(valueView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        row.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        MonochromeSliderView slider = new MonochromeSliderView(this, MAX_PROGRESS);
        slider.setOnProgressChangeListener(progress -> {
            int brightness = BrightnessScale.progressToBrightness(progress, MAX_PROGRESS);
            valueView.setText(String.valueOf(brightness));
            setter.set(brightness);
        });
        row.addView(slider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = UiKit.dp(this, 6);
        parent.addView(row, rowLp);

        return new PresetSliderRow(valueView, slider);
    }

    private static final class PresetSliderRow {
        final TextView valueView;
        final MonochromeSliderView slider;

        PresetSliderRow(TextView valueView, MonochromeSliderView slider) {
            this.valueView = valueView;
            this.slider = slider;
        }

        void bind(int brightness) {
            valueView.setText(String.valueOf(brightness));
            slider.setProgress(BrightnessScale.brightnessToProgress(brightness, MAX_PROGRESS));
        }
    }

    /**
     * Pure-monochrome E-Ink horizontal slider with 40dp touch target and ScrollView drag guard.
     */
    private static final class MonochromeSliderView extends View {
        interface OnProgressChangeListener {
            void onProgressChanged(int progress);
        }

        private final int maxProgress;
        private final Paint trackBgPaint = new Paint();
        private final Paint trackFillPaint = new Paint();
        private final Paint trackBorderPaint = new Paint();
        private final Paint thumbPaint = new Paint();

        private int progress = 0;
        private OnProgressChangeListener listener;

        MonochromeSliderView(Context context, int maxProgress) {
            super(context);
            this.maxProgress = maxProgress;

            trackBgPaint.setColor(Color.WHITE);
            trackBgPaint.setStyle(Paint.Style.FILL);
            trackBgPaint.setAntiAlias(false);

            trackFillPaint.setColor(Color.BLACK);
            trackFillPaint.setStyle(Paint.Style.FILL);
            trackFillPaint.setAntiAlias(false);

            trackBorderPaint.setColor(Color.BLACK);
            trackBorderPaint.setStyle(Paint.Style.STROKE);
            trackBorderPaint.setAntiAlias(false);

            thumbPaint.setColor(Color.BLACK);
            thumbPaint.setStyle(Paint.Style.FILL);
            thumbPaint.setAntiAlias(false);
        }

        void setOnProgressChangeListener(OnProgressChangeListener listener) {
            this.listener = listener;
        }

        /**
         * Updates displayed thumb position programmatically without triggering {@link #listener}.
         */
        void setProgress(int newProgress) {
            int clamped = Math.max(0, Math.min(maxProgress, newProgress));
            if (clamped != progress) {
                progress = clamped;
                invalidate();
            }
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int desiredW = MeasureSpec.getSize(widthMeasureSpec);
            int desiredH = UiKit.dp(getContext(), 40);
            setMeasuredDimension(
                    resolveSize(desiredW, widthMeasureSpec),
                    resolveSize(desiredH, heightMeasureSpec));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            Context ctx = getContext();
            int padX = UiKit.dp(ctx, 8);
            int trackLeft = padX;
            int trackRight = Math.max(trackLeft + 1, getWidth() - padX);
            int trackW = trackRight - trackLeft;
            int centerY = getHeight() / 2;
            int trackHalfH = UiKit.dp(ctx, 5);
            int strokePx = Math.max(1, UiKit.dp(ctx, 2));
            trackBorderPaint.setStrokeWidth(strokePx);

            float frac = maxProgress > 0 ? (progress / (float) maxProgress) : 0f;
            int thumbX = Math.round(trackLeft + frac * trackW);

            canvas.drawRect(trackLeft, centerY - trackHalfH, trackRight, centerY + trackHalfH, trackBgPaint);
            if (thumbX > trackLeft) {
                canvas.drawRect(trackLeft, centerY - trackHalfH, thumbX, centerY + trackHalfH, trackFillPaint);
            }
            float halfStroke = strokePx / 2f;
            canvas.drawRect(
                    trackLeft + halfStroke,
                    centerY - trackHalfH + halfStroke,
                    trackRight - halfStroke,
                    centerY + trackHalfH - halfStroke,
                    trackBorderPaint);

            int thumbHalfW = UiKit.dp(ctx, 6);
            int thumbHalfH = UiKit.dp(ctx, 12);
            canvas.drawRect(
                    thumbX - thumbHalfW,
                    centerY - thumbHalfH,
                    thumbX + thumbHalfW,
                    centerY + thumbHalfH,
                    thumbPaint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                ViewParent parent = getParent();
                if (parent != null) {
                    parent.requestDisallowInterceptTouchEvent(true);
                }
                updateFromTouchX(event.getX());
                return true;
            } else if (action == MotionEvent.ACTION_MOVE) {
                updateFromTouchX(event.getX());
                return true;
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                ViewParent parent = getParent();
                if (parent != null) {
                    parent.requestDisallowInterceptTouchEvent(false);
                }
                if (action == MotionEvent.ACTION_UP) {
                    updateFromTouchX(event.getX());
                }
                return true;
            }
            return super.onTouchEvent(event);
        }

        private void updateFromTouchX(float x) {
            int padX = UiKit.dp(getContext(), 8);
            int trackLeft = padX;
            int trackRight = Math.max(trackLeft + 1, getWidth() - padX);
            float frac = Math.max(0f, Math.min(1f, (x - trackLeft) / (float) (trackRight - trackLeft)));
            int next = Math.round(frac * maxProgress);
            if (next != progress) {
                progress = next;
                invalidate();
                if (listener != null) {
                    listener.onProgressChanged(progress);
                }
            }
        }
    }
}
