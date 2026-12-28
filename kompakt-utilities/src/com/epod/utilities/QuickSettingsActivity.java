package com.epod.utilities;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Stage 2 config screen for Quick Settings (Quick Toggles + Brightness Presets).
 */
public class QuickSettingsActivity extends Activity {
    private static final int MAX_PROGRESS = 100;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private TextView permWriteBtn;
    private TextView permA11yBtn;
    private TextView permSecureBtn;
    private TextView quickSettingsBtn;
    private TextView tailscaleBtn;
    private TextView wirelessAdbBtn;
    private UiKit.SplitEndpointBox endpointBox;

    private TextView autoBeamBtn;
    private LinearLayout beamTargetsContainer;
    private TextView addBeamTargetBtn;
    private AlertDialog beamConfigDialog;

    private PresetSliderRow offRow;
    private PresetSliderRow lowRow;
    private PresetSliderRow medRow;
    private PresetSliderRow highRow;

    private WirelessAdbEndpointMonitor monitor;
    private WirelessAdbEndpointMonitor.State latestState;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
        monitor = new WirelessAdbEndpointMonitor(this, this::onMonitorStateChanged);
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
        if (endpointBox != null) {
            endpointBox.clearCopiedFlash();
        }
        if (monitor != null) {
            monitor.stop();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (endpointBox != null) {
            endpointBox.clearCopiedFlash();
            endpointBox = null;
        }
        if (beamConfigDialog != null) {
            beamConfigDialog.dismiss();
            beamConfigDialog = null;
        }
        super.onDestroy();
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

        LinearLayout topBar = UiKit.makeTopBar(this, "Quick Settings");
        LinearLayout.LayoutParams topBarLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        topBarLp.bottomMargin = UiKit.dp(this, 12);
        root.addView(topBar, topBarLp);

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

        endpointBox = new UiKit.SplitEndpointBox(
                this,
                mainHandler,
                null,
                () -> {
                    if (monitor != null) {
                        monitor.triggerManualBeam();
                    }
                });
        root.addView(endpointBox.container, UiKit.btnParams(this, 8));

        TextView wirelessDebugSettingsBtn = UiKit.makeButton(this, UiKit.FONT_BUTTON, 8);
        wirelessDebugSettingsBtn.setText("Wireless Debugging Settings \u2192");
        wirelessDebugSettingsBtn.setOnClickListener(v -> openWirelessDebuggingSettings());
        root.addView(wirelessDebugSettingsBtn, UiKit.btnParams(this, 10));

        // ADB Beam (Tailscale) Section
        root.addView(UiKit.makeSectionHeader(this, "ADB Beam (Tailscale)"));

        autoBeamBtn = UiKit.makeButton(this, UiKit.FONT_BUTTON, 10);
        autoBeamBtn.setOnClickListener(v -> {
            Prefs.setAdbAutoBeamEnabled(this, !Prefs.isAdbAutoBeamEnabled(this));
            QuickToggleController.onBeamConfigChanged();
            refreshStaticControls();
        });
        root.addView(autoBeamBtn, UiKit.btnParams(this, 8));

        beamTargetsContainer = new LinearLayout(this);
        beamTargetsContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(beamTargetsContainer, UiKit.btnParams(this, 4));

        addBeamTargetBtn = UiKit.makeButton(this, UiKit.FONT_BUTTON, 8);
        addBeamTargetBtn.setText("Add Beam Target");
        addBeamTargetBtn.setOnClickListener(v -> showBeamTargetDialog(null));
        root.addView(addBeamTargetBtn, UiKit.btnParams(this, 10));

        // Brightness Presets Section
        root.addView(UiKit.makeSectionHeader(this, "Brightness Presets"));

        offRow = addPresetRow(root, "Off", v -> Prefs.setBrightOff(this, v));
        lowRow = addPresetRow(root, "Low", v -> Prefs.setBrightLow(this, v));
        medRow = addPresetRow(root, "Medium", v -> Prefs.setBrightMed(this, v));
        highRow = addPresetRow(root, "High", v -> Prefs.setBrightHigh(this, v));

        scroll.addView(root);
        return scroll;
    }

    private void openWirelessDebuggingSettings() {
        Intent highlighted = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        Bundle fragmentArgs = new Bundle();
        fragmentArgs.putString(":settings:fragment_args_key", "toggle_adb_wireless");
        highlighted.putExtra(":settings:fragment_args_key", "toggle_adb_wireless");
        highlighted.putExtra(":settings:show_fragment_args", fragmentArgs);
        try {
            startActivity(highlighted);
            return;
        } catch (RuntimeException ignored) {
        }
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        } catch (RuntimeException e) {
            Toast.makeText(this, "Could not open Wireless Debugging settings", Toast.LENGTH_SHORT).show();
        }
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

    private void onMonitorStateChanged(WirelessAdbEndpointMonitor.State state) {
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
        boolean beamConfigured = Prefs.isAdbBeamConfigured(this);
        boolean autoBeamEnabled = Prefs.isAdbAutoBeamEnabled(this);
        updateStatusAndToggles(new WirelessAdbEndpointMonitor.State(
                tsInstalled,
                tsActive,
                adbOn,
                hasPerm,
                wifi,
                latestState != null ? latestState.displayIp : null,
                latestState != null ? latestState.port : 0,
                beamConfigured,
                autoBeamEnabled,
                latestState != null
                        ? latestState.beamStatus
                        : WirelessAdbEndpointMonitor.BeamStatus.IDLE,
                latestState != null && latestState.beamWarning,
                latestState != null ? latestState.beamMessage : "",
                latestState != null ? latestState.lastBeamedEndpoint : null,
                latestState != null ? latestState.beamTargetStatuses : Collections.emptyMap()));
    }

    private void updateStatusAndToggles(WirelessAdbEndpointMonitor.State state) {
        permSecureBtn.setVisibility(state.hasSecurePerm ? View.GONE : View.VISIBLE);

        if (!state.tailscaleInstalled) {
            UiKit.styleToggle(tailscaleBtn, false, "Tailscale: ON", "Tailscale: Not Installed");
        } else {
            UiKit.styleToggle(tailscaleBtn, state.tailscaleActive, "Tailscale: ON", "Tailscale: OFF");
        }

        UiKit.styleToggle(wirelessAdbBtn, state.adbEnabled, "Wireless ADB: ON", "Wireless ADB: OFF");

        if (endpointBox != null) {
            endpointBox.bind(state);
        }

        UiKit.styleToggle(autoBeamBtn, state.autoBeamEnabled,
                "Auto-Beam over Tailscale: ON",
                "Auto-Beam over Tailscale: OFF");

        renderBeamTargets(state != null ? state.beamTargetStatuses : Collections.emptyMap());
    }

    private void renderBeamTargets(Map<String, String> targetStatuses) {
        if (beamTargetsContainer == null || addBeamTargetBtn == null) {
            return;
        }
        beamTargetsContainer.removeAllViews();
        List<AdbBeamPolicy.Target> targets = Prefs.getAdbBeamTargets(this);
        if (targets.isEmpty()) {
            TextView empty = UiKit.makeText(this, UiKit.FONT_CAPTION, false);
            empty.setText("No beam targets configured");
            empty.setPadding(UiKit.dp(this, 2), UiKit.dp(this, 2), UiKit.dp(this, 2), UiKit.dp(this, 4));
            beamTargetsContainer.addView(empty);
        } else {
            for (AdbBeamPolicy.Target target : targets) {
                beamTargetsContainer.addView(
                        buildBeamTargetRow(target, targetStatuses.get(target.host)),
                        UiKit.btnParams(this, 6));
            }
        }
        if (targets.size() >= AdbBeamPolicy.MAX_TARGETS) {
            addBeamTargetBtn.setVisibility(View.GONE);
        } else {
            addBeamTargetBtn.setVisibility(View.VISIBLE);
            addBeamTargetBtn.setText(targets.isEmpty() ? "Add Beam Target" : "Add Beam Target (" + targets.size() + "/" + AdbBeamPolicy.MAX_TARGETS + ")");
        }
    }

    private View buildBeamTargetRow(AdbBeamPolicy.Target target, String statusText) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.makeBorderBox(this, 6));
        card.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 8), UiKit.dp(this, 10), UiKit.dp(this, 8));

        LinearLayout topLine = new LinearLayout(this);
        topLine.setOrientation(LinearLayout.HORIZONTAL);
        topLine.setGravity(Gravity.CENTER_VERTICAL);

        TextView nameView = UiKit.makeText(this, UiKit.FONT_BODY, true);
        nameView.setText(target.displayName());
        nameView.setMaxLines(1);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        topLine.addView(nameView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (statusText != null && !statusText.isEmpty()) {
            TextView statusView = UiKit.makeText(this, UiKit.FONT_BADGE, true);
            statusView.setText(statusText);
            statusView.setMaxLines(1);
            statusView.setPadding(UiKit.dp(this, 8), 0, 0, 0);
            topLine.addView(statusView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        card.addView(topLine, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView detailView = UiKit.makeText(this, UiKit.FONT_BADGE, false);
        detailView.setFontFeatureSettings("tnum");
        detailView.setMaxLines(1);
        detailView.setEllipsize(TextUtils.TruncateAt.END);
        detailView.setText(target.hostPort() + " \u00b7 " + AdbBeamPolicy.maskToken(target.token));
        card.addView(detailView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        card.setOnClickListener(v -> showBeamTargetDialog(target));
        return card;
    }

    private void showBeamTargetDialog(AdbBeamPolicy.Target existing) {
        if (beamConfigDialog != null) {
            beamConfigDialog.dismiss();
            beamConfigDialog = null;
        }
        final boolean isEdit = existing != null;

        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int pad = UiKit.dp(this, 16);
        form.setPadding(pad, UiKit.dp(this, 10), pad, UiKit.dp(this, 4));

        TextView labelLabel = UiKit.makeText(this, UiKit.FONT_CAPTION, true);
        labelLabel.setText("Label (optional)");
        form.addView(labelLabel);

        final EditText labelInput = new EditText(this);
        labelInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        labelInput.setHint("e.g. steammachine, elitedesk");
        labelInput.setText(isEdit ? existing.label : "");
        labelInput.setSingleLine(true);
        form.addView(labelInput, UiKit.btnParams(this, 8));

        TextView hostLabel = UiKit.makeText(this, UiKit.FONT_CAPTION, true);
        hostLabel.setText("Tailscale Host IP (100.64.0.0/10)");
        form.addView(hostLabel);

        final EditText hostInput = new EditText(this);
        hostInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hostInput.setHint("100.x.x.x");
        hostInput.setText(isEdit ? existing.host : "");
        hostInput.setSingleLine(true);
        form.addView(hostInput, UiKit.btnParams(this, 8));

        TextView portLabel = UiKit.makeText(this, UiKit.FONT_CAPTION, true);
        portLabel.setText("Port (1024-65535)");
        form.addView(portLabel);

        final EditText portInput = new EditText(this);
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        portInput.setHint(String.valueOf(AdbBeamPolicy.DEFAULT_PORT));
        portInput.setText(String.valueOf(isEdit ? existing.port : AdbBeamPolicy.DEFAULT_PORT));
        portInput.setSingleLine(true);
        form.addView(portInput, UiKit.btnParams(this, 8));

        final String existingToken = isEdit ? existing.token : "";
        TextView tokenLabel = UiKit.makeText(this, UiKit.FONT_CAPTION, true);
        tokenLabel.setText("Shared Secret Token");
        form.addView(tokenLabel);

        final EditText tokenInput = new EditText(this);
        tokenInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        tokenInput.setSingleLine(true);
        if (AdbBeamPolicy.isValidToken(existingToken)) {
            tokenInput.setHint("Blank keeps " + AdbBeamPolicy.maskToken(existingToken));
        } else {
            tokenInput.setHint("32-128 char token");
        }
        form.addView(tokenInput);

        ScrollView dialogScroll = new ScrollView(this);
        dialogScroll.addView(form);

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(isEdit ? "Edit Beam Target" : "Add Beam Target")
                .setView(dialogScroll)
                .setPositiveButton("Save", null)
                .setNegativeButton("Cancel", null);
        if (isEdit) {
            builder.setNeutralButton("Remove", (d, which) -> {
                Prefs.removeAdbBeamTarget(this, existing.host);
                QuickToggleController.onBeamConfigChanged();
                refreshStaticControls();
            });
        }
        final AlertDialog dialog = builder.create();

        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String label = labelInput.getText().toString();
            String host = hostInput.getText().toString().trim();
            if (!AdbBeamPolicy.isValidTargetHost(host)) {
                Toast.makeText(this, "Enter a valid Tailscale IP (100.64.0.0/10)", Toast.LENGTH_SHORT).show();
                return;
            }
            int port;
            try {
                port = Integer.parseInt(portInput.getText().toString().trim());
            } catch (NumberFormatException e) {
                Toast.makeText(this, "Enter a valid port (1024-65535)", Toast.LENGTH_SHORT).show();
                return;
            }
            if (!AdbBeamPolicy.isValidTargetPort(port)) {
                Toast.makeText(this, "Port must be 1024-65535", Toast.LENGTH_SHORT).show();
                return;
            }
            String enteredToken = tokenInput.getText().toString().trim();
            String effectiveToken = (enteredToken.isEmpty() && AdbBeamPolicy.isValidToken(existingToken))
                    ? existingToken
                    : enteredToken;
            if (!AdbBeamPolicy.isValidToken(effectiveToken)) {
                Toast.makeText(this, "Token must be 32-128 [A-Za-z0-9_-] chars", Toast.LENGTH_SHORT).show();
                return;
            }

            AdbBeamPolicy.Target target = new AdbBeamPolicy.Target(label, host, port, effectiveToken);
            boolean saved = isEdit
                    ? Prefs.replaceAdbBeamTarget(this, existing.host, target)
                    : Prefs.upsertAdbBeamTarget(this, target);
            if (!saved) {
                Toast.makeText(this, "Maximum " + AdbBeamPolicy.MAX_TARGETS + " targets allowed", Toast.LENGTH_SHORT).show();
                return;
            }
            QuickToggleController.onBeamConfigChanged();
            refreshStaticControls();
            dialog.dismiss();
        }));
        dialog.setOnDismissListener(d -> {
            if (beamConfigDialog == dialog) {
                beamConfigDialog = null;
            }
        });
        beamConfigDialog = dialog;
        dialog.show();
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
