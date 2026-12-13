package com.epod.utilities;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.LocationManager;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * Pure monochrome E-Ink UI for configuring and controlling local File Transfer.
 */
public class FileTransferActivity extends Activity {
    private static final int REQ_STORAGE = 4001;
    private static final int REQ_LOCATION = 4002;

    private static final String[] PIN_MODES = {
        Prefs.PIN_RANDOM, Prefs.PIN_CUSTOM, Prefs.PIN_OFF
    };
    private static final int[] IDLE_TIMEOUTS_MIN = {5, 15, 30, 0};

    private static final int TAB_WIFI = 0;
    private static final int TAB_URL = 1;
    private static final int TAB_TEXT = 2;

    private TextView statusView;
    private TextView errorBanner;
    private TextView permStorageBtn;
    private TextView permLocationBtn;
    private TextView permLocServicesBtn;

    private LinearLayout stoppedPanel;
    private TextView startWifiBtn;
    private TextView startHotspotBtn;
    private TextView wifiPinBtn;
    private TextView hotspotPinBtn;
    private LinearLayout customPinContainer;
    private EditText customPinInput;
    private TextView idleTimeoutBtn;

    private LinearLayout runningPanel;
    private TextView stopServerBtn;
    private TextView primaryUrlView;
    private TextView secondaryUrlsView;
    private TextView activePinView;
    private TextView hotspotCredsView;
    private LinearLayout tabRow;
    private TextView tabWifiBtn;
    private TextView tabUrlBtn;
    private TextView tabTextBtn;
    private LinearLayout qrContainer;
    private QrCodeView qrCodeView;
    private TextView qrCaptionView;
    private LinearLayout textDropContainer;
    private TextView textDropPreview;
    private TextView copyTextBtn;
    private TextView shareClipBtn;
    private TextView textFeedbackView;

    private int pendingStartMode = FileTransferService.MODE_STOPPED;
    private boolean showHotspotLocationPrompt = false;
    private int activeTab = TAB_URL;
    private int lastObservedMode = FileTransferService.MODE_STOPPED;
    private String lastTextFeedback = "";

    private final FileTransferService.Listener serviceListener = this::refresh;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
    }

    @Override
    protected void onResume() {
        super.onResume();
        FileTransferService.addListener(serviceListener);
        refresh();
    }

    @Override
    protected void onPause() {
        FileTransferService.removeListener(serviceListener);
        saveCustomPinFromInput();
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_STORAGE) {
            if (hasStoragePermission()) {
                int mode = pendingStartMode;
                pendingStartMode = FileTransferService.MODE_STOPPED;
                if (mode == FileTransferService.MODE_WIFI) {
                    tryStartWifi();
                } else if (mode == FileTransferService.MODE_HOTSPOT) {
                    tryStartHotspot();
                }
            } else {
                pendingStartMode = FileTransferService.MODE_STOPPED;
            }
            refresh();
        } else if (requestCode == REQ_LOCATION) {
            if (hasLocationPermission()) {
                int mode = pendingStartMode;
                pendingStartMode = FileTransferService.MODE_STOPPED;
                if (mode == FileTransferService.MODE_HOTSPOT) {
                    tryStartHotspot();
                }
            } else {
                pendingStartMode = FileTransferService.MODE_STOPPED;
            }
            refresh();
        }
    }

    // ==================== UI Construction ====================

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        scroll.setFillViewport(true);

        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setPadding(pad, dp(10), pad, dp(12));
        root.setFocusableInTouchMode(true);

        root.addView(UiKit.makeTopBar(this, "File Transfer"));

        statusView = new TextView(this);
        statusView.setTextColor(Color.BLACK);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        statusView.setTypeface(Typeface.DEFAULT_BOLD);
        statusView.setPadding(0, dp(6), 0, dp(6));
        root.addView(statusView);

        errorBanner = new TextView(this);
        errorBanner.setTextColor(Color.BLACK);
        errorBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        errorBanner.setTypeface(Typeface.DEFAULT_BOLD);
        errorBanner.setPadding(dp(10), dp(8), dp(10), dp(8));
        errorBanner.setBackground(makeBorderBox());
        errorBanner.setVisibility(View.GONE);
        root.addView(errorBanner, btnParams(dp(10)));

        // Inline permission prompts (visible only when needed)
        permStorageBtn = makeButton(15, 9);
        permStorageBtn.setText("Grant Storage Permission");
        permStorageBtn.setOnClickListener(v -> requestStoragePermissions());
        root.addView(permStorageBtn, btnParams(dp(8)));

        permLocationBtn = makeButton(15, 9);
        permLocationBtn.setText("Grant Location Permission (for Hotspot)");
        permLocationBtn.setOnClickListener(v -> requestLocationPermission());
        root.addView(permLocationBtn, btnParams(dp(8)));

        permLocServicesBtn = makeButton(15, 9);
        permLocServicesBtn.setText("Enable Location Services (for Hotspot)");
        permLocServicesBtn.setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)));
        root.addView(permLocServicesBtn, btnParams(dp(10)));

        // Stopped panel
        stoppedPanel = buildStoppedPanel();
        root.addView(stoppedPanel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Running panel
        runningPanel = buildRunningPanel();
        root.addView(runningPanel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll.addView(root);
        return scroll;
    }

    private LinearLayout buildStoppedPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);

        startWifiBtn = makeButton(17, 12);
        startWifiBtn.setText("Start Local Wi-Fi");
        startWifiBtn.setOnClickListener(v -> tryStartWifi());
        panel.addView(startWifiBtn, btnParams(dp(8)));

        startHotspotBtn = makeButton(17, 12);
        startHotspotBtn.setText("Start Direct Hotspot");
        startHotspotBtn.setOnClickListener(v -> tryStartHotspot());
        panel.addView(startHotspotBtn, btnParams(dp(12)));

        panel.addView(makeSectionHeader("Security (PIN)"));

        wifiPinBtn = makeButton(16, 10);
        wifiPinBtn.setOnClickListener(v -> {
            String next = nextPinMode(Prefs.getWifiPinMode(this));
            Prefs.setWifiPinMode(this, next);
            refresh();
        });
        panel.addView(wifiPinBtn, btnParams(dp(8)));

        hotspotPinBtn = makeButton(16, 10);
        hotspotPinBtn.setOnClickListener(v -> {
            String next = nextPinMode(Prefs.getHotspotPinMode(this));
            Prefs.setHotspotPinMode(this, next);
            refresh();
        });
        panel.addView(hotspotPinBtn, btnParams(dp(8)));

        customPinContainer = new LinearLayout(this);
        customPinContainer.setOrientation(LinearLayout.HORIZONTAL);
        customPinContainer.setGravity(Gravity.CENTER_VERTICAL);

        TextView pinLbl = new TextView(this);
        pinLbl.setText("Custom PIN (4 digits):");
        pinLbl.setTextColor(Color.BLACK);
        pinLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        pinLbl.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams lblLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lblLp.rightMargin = dp(8);
        customPinContainer.addView(pinLbl, lblLp);

        customPinInput = new EditText(this);
        customPinInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        customPinInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        customPinInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4)});
        customPinInput.setTextColor(Color.BLACK);
        customPinInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        customPinInput.setTypeface(Typeface.DEFAULT_BOLD);
        customPinInput.setGravity(Gravity.CENTER);
        customPinInput.setPadding(dp(10), dp(8), dp(10), dp(8));
        customPinInput.setBackground(makeBorderBox());
        customPinInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override
            public void afterTextChanged(Editable s) {
                Prefs.setCustomPin(FileTransferActivity.this, s.toString());
            }
        });
        customPinContainer.addView(customPinInput, new LinearLayout.LayoutParams(
                dp(88), ViewGroup.LayoutParams.WRAP_CONTENT));
        panel.addView(customPinContainer, btnParams(dp(10)));

        panel.addView(makeSectionHeader("Auto-Stop"));

        idleTimeoutBtn = makeButton(16, 10);
        idleTimeoutBtn.setOnClickListener(v -> {
            int cur = Prefs.getIdleTimeoutMin(this);
            int next = IDLE_TIMEOUTS_MIN[0];
            for (int i = 0; i < IDLE_TIMEOUTS_MIN.length; i++) {
                if (IDLE_TIMEOUTS_MIN[i] == cur) {
                    next = IDLE_TIMEOUTS_MIN[(i + 1) % IDLE_TIMEOUTS_MIN.length];
                    break;
                }
            }
            Prefs.setIdleTimeoutMin(this, next);
            refresh();
        });
        panel.addView(idleTimeoutBtn, btnParams(dp(8)));

        return panel;
    }

    private LinearLayout buildRunningPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);

        stopServerBtn = makeButton(17, 9);
        styleToggle(stopServerBtn, true, "Stop Server", "Stop Server");
        stopServerBtn.setOnClickListener(v -> FileTransferService.stop(this));
        panel.addView(stopServerBtn, btnParams(dp(8)));

        // Info card
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(10), dp(8), dp(10), dp(8));
        card.setBackground(makeBorderBox());

        primaryUrlView = new TextView(this);
        primaryUrlView.setTextColor(Color.BLACK);
        primaryUrlView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        primaryUrlView.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(primaryUrlView);

        secondaryUrlsView = new TextView(this);
        secondaryUrlsView.setTextColor(Color.BLACK);
        secondaryUrlsView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        secondaryUrlsView.setPadding(0, dp(2), 0, 0);
        card.addView(secondaryUrlsView);

        activePinView = new TextView(this);
        activePinView.setTextColor(Color.BLACK);
        activePinView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        activePinView.setTypeface(Typeface.DEFAULT_BOLD);
        activePinView.setPadding(0, dp(3), 0, 0);
        card.addView(activePinView);

        hotspotCredsView = new TextView(this);
        hotspotCredsView.setTextColor(Color.BLACK);
        hotspotCredsView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        hotspotCredsView.setPadding(0, dp(3), 0, 0);
        card.addView(hotspotCredsView);

        panel.addView(card, btnParams(dp(8)));

        // Tab row: [1. Wi-Fi | 2. URL | Text] in Hotspot mode, [QR Code | Text Drop] in Local Wi-Fi
        tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);

        tabWifiBtn = makeTabButton();
        tabWifiBtn.setOnClickListener(v -> {
            activeTab = TAB_WIFI;
            refresh();
        });
        LinearLayout.LayoutParams tWifiLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tWifiLp.rightMargin = dp(6);
        tabRow.addView(tabWifiBtn, tWifiLp);

        tabUrlBtn = makeTabButton();
        tabUrlBtn.setOnClickListener(v -> {
            activeTab = TAB_URL;
            refresh();
        });
        LinearLayout.LayoutParams tUrlLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tUrlLp.rightMargin = dp(6);
        tabRow.addView(tabUrlBtn, tUrlLp);

        tabTextBtn = makeTabButton();
        tabTextBtn.setOnClickListener(v -> {
            activeTab = TAB_TEXT;
            refresh();
        });
        tabRow.addView(tabTextBtn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        panel.addView(tabRow, btnParams(dp(8)));

        // QR Code tab content
        qrContainer = new LinearLayout(this);
        qrContainer.setOrientation(LinearLayout.VERTICAL);

        qrCodeView = new QrCodeView(this);
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qrLp.gravity = Gravity.CENTER_HORIZONTAL;
        qrLp.bottomMargin = dp(4);
        qrContainer.addView(qrCodeView, qrLp);

        qrCaptionView = new TextView(this);
        qrCaptionView.setTextColor(Color.BLACK);
        qrCaptionView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        qrCaptionView.setGravity(Gravity.CENTER);
        qrContainer.addView(qrCaptionView);

        panel.addView(qrContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Text Drop tab content
        textDropContainer = new LinearLayout(this);
        textDropContainer.setOrientation(LinearLayout.VERTICAL);

        textDropPreview = new TextView(this);
        textDropPreview.setTextColor(Color.BLACK);
        textDropPreview.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        textDropPreview.setMaxLines(5);
        textDropPreview.setPadding(dp(10), dp(8), dp(10), dp(8));
        textDropPreview.setBackground(makeBorderBox());
        textDropContainer.addView(textDropPreview, btnParams(dp(8)));

        LinearLayout textBtnRow = new LinearLayout(this);
        textBtnRow.setOrientation(LinearLayout.HORIZONTAL);

        copyTextBtn = makeButton(15, 9);
        copyTextBtn.setText("Copy");
        copyTextBtn.setOnClickListener(v -> copyLatestTextDrop());
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        copyLp.rightMargin = dp(8);
        textBtnRow.addView(copyTextBtn, copyLp);

        shareClipBtn = makeButton(15, 9);
        shareClipBtn.setText("Share Clipboard");
        shareClipBtn.setOnClickListener(v -> shareClipboardToServer());
        textBtnRow.addView(shareClipBtn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        textDropContainer.addView(textBtnRow, btnParams(dp(4)));

        textFeedbackView = new TextView(this);
        textFeedbackView.setTextColor(Color.BLACK);
        textFeedbackView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        textFeedbackView.setVisibility(View.GONE);
        textDropContainer.addView(textFeedbackView);

        panel.addView(textDropContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return panel;
    }

    // ==================== Actions & Permissions ====================

    private boolean validateCustomPinForMode(String pinMode) {
        saveCustomPinFromInput();
        if (Prefs.PIN_CUSTOM.equals(pinMode) && Prefs.getCustomPin(this).length() != 4) {
            errorBanner.setText("Custom PIN must be 4 digits.");
            errorBanner.setVisibility(View.VISIBLE);
            customPinInput.requestFocus();
            return false;
        }
        return true;
    }

    private void tryStartWifi() {
        FileTransferService.clearLastError();
        if (!validateCustomPinForMode(Prefs.getWifiPinMode(this))) {
            return;
        }
        if (!hasStoragePermission()) {
            pendingStartMode = FileTransferService.MODE_WIFI;
            requestStoragePermissions();
            return;
        }
        pendingStartMode = FileTransferService.MODE_STOPPED;
        FileTransferService.startWifi(this);
        refresh();
    }

    private void tryStartHotspot() {
        FileTransferService.clearLastError();
        if (!validateCustomPinForMode(Prefs.getHotspotPinMode(this))) {
            return;
        }
        if (!hasStoragePermission()) {
            pendingStartMode = FileTransferService.MODE_HOTSPOT;
            requestStoragePermissions();
            return;
        }
        if (!hasLocationPermission()) {
            showHotspotLocationPrompt = true;
            pendingStartMode = FileTransferService.MODE_HOTSPOT;
            requestLocationPermission();
            refresh();
            return;
        }
        if (!isLocationServicesEnabled()) {
            showHotspotLocationPrompt = true;
            pendingStartMode = FileTransferService.MODE_STOPPED;
            refresh();
            return;
        }
        showHotspotLocationPrompt = false;
        pendingStartMode = FileTransferService.MODE_STOPPED;
        FileTransferService.startHotspot(this);
        refresh();
    }

    private boolean hasStoragePermission() {
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestStoragePermissions() {
        requestPermissions(new String[]{
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        }, REQ_STORAGE);
    }

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestLocationPermission() {
        requestPermissions(new String[]{
            Manifest.permission.ACCESS_FINE_LOCATION
        }, REQ_LOCATION);
    }

    private boolean isLocationServicesEnabled() {
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        return lm != null && lm.isLocationEnabled();
    }

    private void copyLatestTextDrop() {
        String text = Prefs.getLastTextDrop(this);
        if (text.isEmpty()) {
            lastTextFeedback = "No text drop to copy.";
            refresh();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("File Transfer", text));
            lastTextFeedback = "Copied to clipboard.";
        }
        refresh();
    }

    private void shareClipboardToServer() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        String clipText = "";
        if (cm != null && cm.hasPrimaryClip()) {
            ClipData clip = cm.getPrimaryClip();
            if (clip != null && clip.getItemCount() > 0) {
                CharSequence cs = clip.getItemAt(0).coerceToText(this);
                if (cs != null) {
                    clipText = cs.toString();
                }
            }
        }
        if (clipText.isEmpty()) {
            lastTextFeedback = "Clipboard is empty.";
            refresh();
            return;
        }
        FileTransferService.updateSharedText(this, clipText);
        lastTextFeedback = "Shared clipboard to web UI.";
        refresh();
    }

    private void saveCustomPinFromInput() {
        if (customPinInput != null) {
            Prefs.setCustomPin(this, customPinInput.getText().toString());
        }
    }

    // ==================== Refresh ====================

    private void refresh() {
        boolean running = FileTransferService.isRunning();
        boolean starting = FileTransferService.isStarting();
        int mode = FileTransferService.getMode();
        String err = FileTransferService.getLastError();

        if (running && lastObservedMode != mode) {
            activeTab = (mode == FileTransferService.MODE_HOTSPOT) ? TAB_WIFI : TAB_URL;
            lastTextFeedback = "";
        } else if (!running) {
            lastTextFeedback = "";
        }
        lastObservedMode = running ? mode : FileTransferService.MODE_STOPPED;

        if (running) {
            statusView.setText(mode == FileTransferService.MODE_HOTSPOT
                    ? "Status: Running (Direct Hotspot)"
                    : "Status: Running (Local Wi-Fi)");
        } else if (starting) {
            statusView.setText(mode == FileTransferService.MODE_HOTSPOT
                    ? "Status: Starting Direct Hotspot..."
                    : "Status: Starting Local Wi-Fi...");
        } else {
            statusView.setText("Status: Stopped");
        }

        if (err != null && !err.isEmpty() && !running && !starting) {
            errorBanner.setText(err);
            errorBanner.setVisibility(View.VISIBLE);
        } else if (showHotspotLocationPrompt && !running && !starting && !isLocationServicesEnabled()) {
            errorBanner.setText("Direct Hotspot requires Location Services to be enabled.");
            errorBanner.setVisibility(View.VISIBLE);
        } else {
            errorBanner.setVisibility(View.GONE);
        }

        // Inline permission prompts (only when stopped and needed)
        boolean needStorage = !running && !hasStoragePermission();
        permStorageBtn.setVisibility(needStorage ? View.VISIBLE : View.GONE);

        boolean locPermOk = hasLocationPermission();
        boolean locSvcOk = isLocationServicesEnabled();
        if (locPermOk && locSvcOk) {
            showHotspotLocationPrompt = false;
        }
        permLocationBtn.setVisibility(!running && showHotspotLocationPrompt && !locPermOk
                ? View.VISIBLE : View.GONE);
        permLocServicesBtn.setVisibility(!running && showHotspotLocationPrompt && !locSvcOk
                ? View.VISIBLE : View.GONE);

        if (running) {
            stoppedPanel.setVisibility(View.GONE);
            runningPanel.setVisibility(View.VISIBLE);
            refreshRunningPanel(mode);
        } else {
            runningPanel.setVisibility(View.GONE);
            stoppedPanel.setVisibility(View.VISIBLE);
            refreshStoppedPanel(starting);
        }
    }

    private void refreshStoppedPanel(boolean starting) {
        startWifiBtn.setEnabled(!starting);
        startHotspotBtn.setEnabled(!starting);
        startWifiBtn.setText(starting && FileTransferService.getMode() == FileTransferService.MODE_WIFI
                ? "Starting Local Wi-Fi..."
                : "Start Local Wi-Fi");
        startHotspotBtn.setText(starting && FileTransferService.getMode() == FileTransferService.MODE_HOTSPOT
                ? "Starting Direct Hotspot..."
                : "Start Direct Hotspot");

        String wifiPinMode = Prefs.getWifiPinMode(this);
        String hotspotPinMode = Prefs.getHotspotPinMode(this);
        wifiPinBtn.setText("Wi-Fi PIN: " + formatPinModeLabel(wifiPinMode));
        hotspotPinBtn.setText("Hotspot PIN: " + formatPinModeLabel(hotspotPinMode));

        boolean showCustomPin = Prefs.PIN_CUSTOM.equals(wifiPinMode)
                || Prefs.PIN_CUSTOM.equals(hotspotPinMode);
        customPinContainer.setVisibility(showCustomPin ? View.VISIBLE : View.GONE);
        if (showCustomPin && !customPinInput.hasFocus()) {
            String savedPin = Prefs.getCustomPin(this);
            if (!savedPin.equals(customPinInput.getText().toString())) {
                customPinInput.setText(savedPin);
            }
        }

        int timeoutMin = Prefs.getIdleTimeoutMin(this);
        idleTimeoutBtn.setText("Idle auto-stop: " + (timeoutMin == 0 ? "Never" : timeoutMin + "m"));
    }

    private void refreshRunningPanel(int mode) {
        String primaryUrl = FileTransferService.getPrimaryUrl();
        primaryUrlView.setText(primaryUrl);

        List<String> secondary = FileTransferService.getSecondaryUrls();
        if (secondary.isEmpty()) {
            secondaryUrlsView.setVisibility(View.GONE);
        } else {
            StringBuilder sb = new StringBuilder("Also: ");
            for (int i = 0; i < secondary.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(secondary.get(i));
            }
            secondaryUrlsView.setText(sb.toString());
            secondaryUrlsView.setVisibility(View.VISIBLE);
        }

        String pin = FileTransferService.getActivePin();
        if (pin != null && !pin.isEmpty()) {
            activePinView.setText("PIN: " + pin);
            activePinView.setVisibility(View.VISIBLE);
        } else {
            activePinView.setVisibility(View.GONE);
        }

        boolean isHotspot = (mode == FileTransferService.MODE_HOTSPOT);
        if (!isHotspot && activeTab == TAB_WIFI) {
            activeTab = TAB_URL;
        }
        if (isHotspot) {
            String ssid = FileTransferService.getHotspotSsid();
            String pass = FileTransferService.getHotspotPassword();
            hotspotCredsView.setText("Wi-Fi: " + ssid + "\nPassword: " + pass);
            hotspotCredsView.setVisibility(View.VISIBLE);

            tabWifiBtn.setVisibility(View.VISIBLE);
            styleToggle(tabWifiBtn, activeTab == TAB_WIFI, "1. Wi-Fi", "1. Wi-Fi");
            styleToggle(tabUrlBtn, activeTab == TAB_URL, "2. URL", "2. URL");
            styleToggle(tabTextBtn, activeTab == TAB_TEXT, "Text", "Text");

            if (activeTab == TAB_WIFI) {
                qrCodeView.setPayload(buildWifiQrPayload(ssid, pass));
                qrCaptionView.setText("Scan to join hotspot Wi-Fi");
            } else if (activeTab == TAB_URL) {
                qrCodeView.setPayload(primaryUrl);
                qrCaptionView.setText("Scan to open " + primaryUrl);
            }
        } else {
            hotspotCredsView.setVisibility(View.GONE);
            tabWifiBtn.setVisibility(View.GONE);
            styleToggle(tabUrlBtn, activeTab == TAB_URL, "QR Code", "QR Code");
            styleToggle(tabTextBtn, activeTab == TAB_TEXT, "Text Drop", "Text Drop");

            if (activeTab == TAB_URL) {
                qrCodeView.setPayload(primaryUrl);
                qrCaptionView.setText("Scan to open " + primaryUrl);
            }
        }

        boolean showTextTab = (activeTab == TAB_TEXT);
        qrContainer.setVisibility(showTextTab ? View.GONE : View.VISIBLE);
        textDropContainer.setVisibility(showTextTab ? View.VISIBLE : View.GONE);

        String textDrop = Prefs.getLastTextDrop(this);
        textDropPreview.setText(textDrop.isEmpty() ? "(none)" : textDrop);
        if (lastTextFeedback.isEmpty()) {
            textFeedbackView.setVisibility(View.GONE);
        } else {
            textFeedbackView.setText(lastTextFeedback);
            textFeedbackView.setVisibility(View.VISIBLE);
        }
    }

    // ==================== Formatting & QR Helpers ====================

    private static String nextPinMode(String current) {
        for (int i = 0; i < PIN_MODES.length; i++) {
            if (PIN_MODES[i].equals(current)) {
                return PIN_MODES[(i + 1) % PIN_MODES.length];
            }
        }
        return PIN_MODES[0];
    }

    private static String formatPinModeLabel(String mode) {
        if (Prefs.PIN_CUSTOM.equals(mode)) return "Custom";
        if (Prefs.PIN_OFF.equals(mode)) return "Off";
        return "Random";
    }

    static String buildWifiQrPayload(String ssid, String password) {
        String escSsid = escapeWifiQrField(ssid);
        String escPass = escapeWifiQrField(password);
        if (escPass.isEmpty()) {
            return "WIFI:T:nopass;S:" + escSsid + ";;";
        }
        return "WIFI:T:WPA;S:" + escSsid + ";P:" + escPass + ";;";
    }

    private static String escapeWifiQrField(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 4);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == ';' || c == ',' || c == ':' || c == '"') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    // ==================== Monochrome UI Helpers ====================

    private TextView makeTabButton() {
        TextView tv = makeButton(14, 7);
        tv.setSingleLine(true);
        tv.setPadding(dp(4), dp(7), dp(4), dp(7));
        return tv;
    }

    private TextView makeSectionHeader(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.BLACK);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(6), 0, dp(6));
        return tv;
    }

    private TextView makeButton(int textSp, int vPadDp) {
        TextView tv = new TextView(this);
        tv.setTextColor(Color.BLACK);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(10), dp(vPadDp), dp(10), dp(vPadDp));
        tv.setBackground(makeBorderBox());
        return tv;
    }

    private GradientDrawable makeBorderBox() {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setStroke(dp(2), Color.BLACK);
        bg.setCornerRadius(dp(6));
        return bg;
    }

    private LinearLayout.LayoutParams btnParams(int bottomMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = bottomMargin;
        return lp;
    }

    private void styleToggle(TextView tv, boolean active, String activeText, String inactiveText) {
        GradientDrawable bg = (GradientDrawable) tv.getBackground();
        if (active) {
            bg.setColor(Color.BLACK);
            tv.setTextColor(Color.WHITE);
            tv.setText(activeText);
        } else {
            bg.setColor(Color.WHITE);
            tv.setTextColor(Color.BLACK);
            tv.setText(inactiveText);
        }
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    /**
     * Crisp integer-scaled monochrome QR code View with 4-module white quiet zone.
     */
    private final class QrCodeView extends View {
        private static final int QUIET_MODULES = 4;
        private final Paint darkPaint = new Paint();
        private String lastPayload;
        private boolean[][] matrix;

        QrCodeView(Context context) {
            super(context);
            darkPaint.setColor(Color.BLACK);
            darkPaint.setStyle(Paint.Style.FILL);
            darkPaint.setAntiAlias(false);
        }

        void setPayload(String payload) {
            String safe = payload != null ? payload : "";
            if (safe.equals(lastPayload)) {
                return;
            }
            lastPayload = safe;
            if (safe.isEmpty()) {
                matrix = null;
            } else {
                try {
                    matrix = QrEncoder.encode(safe);
                } catch (IllegalArgumentException e) {
                    matrix = null;
                }
            }
            requestLayout();
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (matrix == null || matrix.length == 0) {
                setMeasuredDimension(0, 0);
                return;
            }
            int availW = MeasureSpec.getSize(widthMeasureSpec);
            if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED || availW <= 0) {
                availW = dp(168);
            }
            int targetPx = Math.min(availW, dp(168));
            int totalModules = matrix.length + QUIET_MODULES * 2;
            int modulePx = Math.max(1, targetPx / totalModules);
            int sizePx = modulePx * totalModules;
            setMeasuredDimension(sizePx, sizePx);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawColor(Color.WHITE);
            if (matrix == null || matrix.length == 0) {
                return;
            }
            int n = matrix.length;
            int totalModules = n + QUIET_MODULES * 2;
            int modulePx = Math.max(1, Math.min(getWidth(), getHeight()) / totalModules);
            int drawSize = modulePx * totalModules;
            int offsetX = (getWidth() - drawSize) / 2;
            int offsetY = (getHeight() - drawSize) / 2;

            for (int y = 0; y < n; y++) {
                boolean[] row = matrix[y];
                int top = offsetY + (y + QUIET_MODULES) * modulePx;
                int bottom = top + modulePx;
                for (int x = 0; x < n; x++) {
                    if (row[x]) {
                        int left = offsetX + (x + QUIET_MODULES) * modulePx;
                        canvas.drawRect(left, top, left + modulePx, bottom, darkPaint);
                    }
                }
            }
        }
    }
}
