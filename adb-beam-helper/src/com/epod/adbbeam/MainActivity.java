package com.epod.adbbeam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.epod.utilities.AdbBeamPolicy;

import java.util.List;
import java.util.Map;

/**
 * Minimal status, target inspection, manual beam, and Tasker intent reference UI.
 * Opening once also clears Android's initial stopped state so Tasker broadcasts deliver immediately.
 */
public final class MainActivity extends Activity {
    private boolean darkMode;
    private int colorBg;
    private int colorCard;
    private int colorBorder;
    private int colorText;
    private int colorSubtext;
    private int colorAccent;
    private int colorAccentText;

    private TextView statusBodyView;
    private TextView lastRunView;
    private Button beamNowBtn;
    private LinearLayout targetsContainer;
    private Switch toastSwitch;

    private final Runnable stateListener = this::refreshUi;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initPalette();
        setContentView(buildContentView());
    }

    @Override
    protected void onResume() {
        super.onResume();
        BeamRunner.addStateListener(stateListener);
        refreshUi();
    }

    @Override
    protected void onPause() {
        BeamRunner.removeStateListener(stateListener);
        super.onPause();
    }

    private void initPalette() {
        int nightFlags = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        darkMode = (nightFlags == Configuration.UI_MODE_NIGHT_YES);
        if (darkMode) {
            colorBg = Color.parseColor("#0F172A");
            colorCard = Color.parseColor("#1E293B");
            colorBorder = Color.parseColor("#334155");
            colorText = Color.parseColor("#F8FAFC");
            colorSubtext = Color.parseColor("#94A3B8");
            colorAccent = Color.parseColor("#38BDF8");
            colorAccentText = Color.parseColor("#0F172A");
        } else {
            colorBg = Color.parseColor("#F8FAFC");
            colorCard = Color.parseColor("#FFFFFF");
            colorBorder = Color.parseColor("#CBD5E1");
            colorText = Color.parseColor("#0F172A");
            colorSubtext = Color.parseColor("#475569");
            colorAccent = Color.parseColor("#0284C7");
            colorAccentText = Color.parseColor("#FFFFFF");
        }
    }

    private View buildContentView() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(colorBg);
        scroll.setFillViewport(true);

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        final int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            root.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom);
            return insets;
        });

        TextView title = new TextView(this);
        title.setText("ADB Beam");
        title.setTextSize(24f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(colorText);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Tasker-triggered Tailscale Wireless ADB helper");
        subtitle.setTextSize(13f);
        subtitle.setTextColor(colorSubtext);
        subtitle.setPadding(0, dp(2), 0, dp(14));
        root.addView(subtitle);

        // Live status card
        LinearLayout statusCard = makeCard();
        statusCard.addView(makeSectionHeader("Device Status"));
        statusBodyView = new TextView(this);
        statusBodyView.setTextSize(14f);
        statusBodyView.setTextColor(colorText);
        statusBodyView.setLineSpacing(dp(3), 1f);
        statusBodyView.setPadding(0, dp(6), 0, dp(10));
        statusCard.addView(statusBodyView);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        beamNowBtn = makeButton("Beam Now", true);
        beamNowBtn.setOnClickListener(v -> triggerManualBeam());
        LinearLayout.LayoutParams beamLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        beamLp.rightMargin = dp(8);
        actionRow.addView(beamNowBtn, beamLp);

        Button refreshBtn = makeButton("Refresh", false);
        refreshBtn.setOnClickListener(v -> refreshUi());
        actionRow.addView(refreshBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        statusCard.addView(actionRow);

        lastRunView = new TextView(this);
        lastRunView.setTextSize(13f);
        lastRunView.setTextColor(colorSubtext);
        lastRunView.setPadding(0, dp(10), 0, 0);
        statusCard.addView(lastRunView);
        root.addView(statusCard, cardParams());

        // Targets card
        LinearLayout targetsCard = makeCard();
        LinearLayout targetsHeader = new LinearLayout(this);
        targetsHeader.setOrientation(LinearLayout.HORIZONTAL);
        targetsHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView targetsTitle = makeSectionHeader("Targets (max " + AdbBeamPolicy.MAX_TARGETS + ")");
        targetsHeader.addView(targetsTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button addTargetBtn = makeButton("+ Add", false);
        addTargetBtn.setOnClickListener(v -> showAddTargetDialog());
        targetsHeader.addView(addTargetBtn);
        targetsCard.addView(targetsHeader);

        targetsContainer = new LinearLayout(this);
        targetsContainer.setOrientation(LinearLayout.VERTICAL);
        targetsContainer.setPadding(0, dp(8), 0, 0);
        targetsCard.addView(targetsContainer);

        TextView provisionTip = new TextView(this);
        provisionTip.setText("Tip: Provision hosts automatically over ADB with ./scripts/setup-adb-beam.sh on each Linux host.");
        provisionTip.setTextSize(12f);
        provisionTip.setTextColor(colorSubtext);
        provisionTip.setPadding(0, dp(8), 0, 0);
        targetsCard.addView(provisionTip);
        root.addView(targetsCard, cardParams());

        // Preferences card
        LinearLayout prefCard = makeCard();
        LinearLayout toastRow = new LinearLayout(this);
        toastRow.setOrientation(LinearLayout.HORIZONTAL);
        toastRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView toastLabel = new TextView(this);
        toastLabel.setText("Show toast on Tasker beam");
        toastLabel.setTextSize(14f);
        toastLabel.setTextColor(colorText);
        toastRow.addView(toastLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        toastSwitch = new Switch(this);
        toastSwitch.setChecked(BeamPrefs.isShowTaskerToast(this));
        toastSwitch.setOnCheckedChangeListener((btn, checked) -> BeamPrefs.setShowTaskerToast(this, checked));
        toastRow.addView(toastSwitch);
        prefCard.addView(toastRow);
        root.addView(prefCard, cardParams());

        // Tasker setup reference card
        LinearLayout taskerCard = makeCard();
        taskerCard.addView(makeSectionHeader("Tasker Send Intent"));
        TextView taskerText = new TextView(this);
        taskerText.setText(BeamRunPolicy.buildTaskerIntentSummary());
        taskerText.setTextSize(12.5f);
        taskerText.setTypeface(Typeface.MONOSPACE);
        taskerText.setTextColor(colorText);
        taskerText.setPadding(0, dp(6), 0, dp(10));
        taskerCard.addView(taskerText);

        Button copyTaskerBtn = makeButton("Copy Intent Details", false);
        copyTaskerBtn.setOnClickListener(v -> copyToClipboard("Tasker ADB Beam Intent", BeamRunPolicy.buildTaskerIntentSummary()));
        taskerCard.addView(copyTaskerBtn);
        root.addView(taskerCard, cardParams());

        scroll.addView(root);
        return scroll;
    }

    private void triggerManualBeam() {
        beamNowBtn.setEnabled(false);
        beamNowBtn.setText("Beaming\u2026");
        BeamRunner.runAsync(this, true, 0, true, 0L, outcome -> runOnUiThread(this::refreshUi));
    }

    private void refreshUi() {
        boolean running = BeamRunner.isRunning();
        boolean vpnActive = NetworkInspect.isVpnActive(this);
        String tailscaleIp = NetworkInspect.findTailscaleIp();
        boolean wifiConnected = NetworkInspect.isWifiConnected(this);
        boolean adbEnabled = NetworkInspect.isWirelessAdbEnabled(this);
        int cachedPort = BeamPrefs.getLastAdbPort(this);

        String tsLine = (vpnActive && tailscaleIp != null)
                ? ("Active (" + tailscaleIp + ")")
                : (vpnActive ? "VPN active (non-Tailscale)" : "Off");
        String adbLine = adbEnabled
                ? (cachedPort > 0 ? "Enabled (last port :" + cachedPort + ")" : "Enabled")
                : "Off";
        String wifiLine = wifiConnected ? "Connected" : "Disconnected";

        statusBodyView.setText(
                "Tailscale: " + tsLine + "\n"
                        + "Wireless ADB: " + adbLine + "\n"
                        + "Wi-Fi: " + wifiLine);

        beamNowBtn.setEnabled(!running);
        beamNowBtn.setText(running ? "Beaming\u2026" : "Beam Now");

        BeamPrefs.LastRun last = BeamPrefs.getLastRun(this);
        if (last.timestampMs > 0L) {
            String age = BeamRunPolicy.formatRelativeAge(last.timestampMs, System.currentTimeMillis());
            String epPart = last.endpoint.isEmpty() ? "" : (" \u00b7 " + last.endpoint);
            lastRunView.setText("Last beam: " + last.summary + epPart + " (" + age + ")");
        } else {
            lastRunView.setText("Last beam: Never");
        }

        toastSwitch.setChecked(BeamPrefs.isShowTaskerToast(this));
        rebuildTargetRows(last.targetStatuses);
    }

    private void rebuildTargetRows(Map<String, String> lastStatuses) {
        targetsContainer.removeAllViews();
        List<AdbBeamPolicy.Target> targets = BeamPrefs.getTargets(this);
        if (targets.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No hosts configured yet.");
            empty.setTextSize(13.5f);
            empty.setTextColor(colorSubtext);
            targetsContainer.addView(empty);
            return;
        }

        for (AdbBeamPolicy.Target target : targets) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(6), 0, dp(6));

            LinearLayout infoCol = new LinearLayout(this);
            infoCol.setOrientation(LinearLayout.VERTICAL);

            String status = lastStatuses.get(target.host);
            String titleLine = target.displayName()
                    + (status != null && !status.isEmpty() ? (" \u00b7 " + status) : "");
            TextView nameView = new TextView(this);
            nameView.setText(titleLine);
            nameView.setTextSize(14f);
            nameView.setTypeface(Typeface.DEFAULT_BOLD);
            nameView.setTextColor(colorText);
            infoCol.addView(nameView);

            TextView detailView = new TextView(this);
            detailView.setText(target.hostPort() + " \u00b7 " + AdbBeamPolicy.maskToken(target.token));
            detailView.setTextSize(12f);
            detailView.setTextColor(colorSubtext);
            infoCol.addView(detailView);

            row.addView(infoCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button removeBtn = makeButton("Remove", false);
            removeBtn.setOnClickListener(v -> {
                BeamPrefs.removeTarget(this, target.host);
                BeamRunner.notifyStateChanged(this);
                refreshUi();
            });
            row.addView(removeBtn);
            targetsContainer.addView(row);
        }
    }

    private void showAddTargetDialog() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int p = dp(18);
        form.setPadding(p, dp(10), p, 0);

        EditText labelInput = new EditText(this);
        labelInput.setHint("Label (e.g. elitedesk-server)");
        form.addView(labelInput);

        EditText hostInput = new EditText(this);
        hostInput.setHint("Tailscale IPv4 (100.x.y.z)");
        form.addView(hostInput);

        EditText portInput = new EditText(this);
        portInput.setHint("Port (default 18765)");
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        portInput.setText(String.valueOf(AdbBeamPolicy.DEFAULT_PORT));
        form.addView(portInput);

        EditText tokenInput = new EditText(this);
        tokenInput.setHint("256-bit shared token");
        tokenInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        form.addView(tokenInput);

        new AlertDialog.Builder(this)
                .setTitle("Add Beam Target")
                .setView(form)
                .setPositiveButton("Save", (dialog, which) -> {
                    String label = labelInput.getText().toString().trim();
                    String host = hostInput.getText().toString().trim();
                    String portRaw = portInput.getText().toString().trim();
                    String token = tokenInput.getText().toString().trim();
                    int port = AdbBeamPolicy.DEFAULT_PORT;
                    if (!portRaw.isEmpty()) {
                        try {
                            port = Integer.parseInt(portRaw);
                        } catch (NumberFormatException e) {
                            port = -1;
                        }
                    }
                    AdbBeamPolicy.Target target = new AdbBeamPolicy.Target(label, host, port, token);
                    if (!target.isValid()) {
                        Toast.makeText(this, "Invalid Tailscale IP, port, or token", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (!BeamPrefs.upsertTarget(this, target)) {
                        Toast.makeText(this, "Max " + AdbBeamPolicy.MAX_TARGETS + " targets reached", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    BeamRunner.notifyStateChanged(this);
                    refreshUi();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void copyToClipboard(String label, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show();
        }
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(14);
        card.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(colorCard);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), colorBorder);
        card.setBackground(bg);
        return card;
    }

    private LinearLayout.LayoutParams cardParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        return lp;
    }

    private TextView makeSectionHeader(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(15f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(colorText);
        return tv;
    }

    private Button makeButton(String text, boolean primary) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextSize(13.5f);
        btn.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        if (primary) {
            bg.setColor(colorAccent);
            btn.setTextColor(colorAccentText);
        } else {
            bg.setColor(Color.TRANSPARENT);
            bg.setStroke(dp(1), colorBorder);
            btn.setTextColor(colorText);
        }
        btn.setBackground(bg);
        return btn;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
