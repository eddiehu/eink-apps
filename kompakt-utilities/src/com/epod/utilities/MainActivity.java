package com.epod.utilities;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.wifi.WifiManager;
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

public class MainActivity extends Activity {
    private static final int[] DELAYS = {0, 15, 30, 60};
    private static final int[] SLEEP_DELAYS = {60, 120, 300, 600};

    private TextView statusView;
    private TextView wifiToggleBtn;
    private TextView delayBtn;
    private TextView chargingBtn;
    private TextView screenSleepBtn;
    private TextView screenSleepDelayBtn;
    private EditText offInput;
    private EditText lowInput;
    private EditText highInput;
    private TextView permWriteBtn;
    private TextView permA11yBtn;
    private TextView fileTransferBtn;
    private TextView lastEventView;

    private final FileTransferService.Listener ftListener = this::refresh;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WifiSleepService.syncState(this);
        setContentView(buildUi());
    }

    @Override
    protected void onResume() {
        super.onResume();
        FileTransferService.addListener(ftListener);
        refresh();
    }

    @Override
    protected void onPause() {
        FileTransferService.removeListener(ftListener);
        commitInputs();
        super.onPause();
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        scroll.setFillViewport(true);

        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setPadding(pad, dp(18), pad, dp(24));
        root.setFocusableInTouchMode(true);

        TextView title = new TextView(this);
        title.setText("Utilities");
        title.setTextColor(Color.BLACK);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setTextColor(Color.BLACK);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusView.setPadding(0, dp(4), 0, dp(12));
        root.addView(statusView);

        permWriteBtn = makeButton(13, 10);
        permWriteBtn.setOnClickListener(v -> {
            Intent i = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        });
        root.addView(permWriteBtn, btnParams(dp(8)));

        permA11yBtn = makeButton(13, 10);
        permA11yBtn.setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(permA11yBtn, btnParams(dp(12)));

        fileTransferBtn = makeButton(14, 11);
        fileTransferBtn.setOnClickListener(v ->
                startActivity(new Intent(this, FileTransferActivity.class)));
        root.addView(fileTransferBtn, btnParams(dp(12)));

        root.addView(makeSectionHeader("Quick Brightness"));

        LinearLayout presetsRow = new LinearLayout(this);
        presetsRow.setOrientation(LinearLayout.HORIZONTAL);
        offInput = addPresetColumn(presetsRow, "Off",
                v -> Prefs.setBrightOff(this, v), dp(8));
        lowInput = addPresetColumn(presetsRow, "Low",
                v -> Prefs.setBrightLow(this, v), dp(8));
        highInput = addPresetColumn(presetsRow, "High",
                v -> Prefs.setBrightHigh(this, v), 0);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        prLp.bottomMargin = dp(6);
        root.addView(presetsRow, prLp);

        TextView rangeHint = new TextView(this);
        rangeHint.setText("Values: 1 (off) – 255 (max)");
        rangeHint.setTextColor(Color.BLACK);
        rangeHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        rangeHint.setPadding(0, 0, 0, dp(10));
        root.addView(rangeHint);

        root.addView(makeSectionHeader("Screen Sleep"));

        screenSleepBtn = makeButton(14, 11);
        screenSleepBtn.setOnClickListener(v -> {
            Prefs.setBacklightTimeoutEnabled(this, !Prefs.isBacklightTimeoutEnabled(this));
            UtilitiesAccessibilityService.onSettingsChanged(this);
            refresh();
        });
        root.addView(screenSleepBtn, btnParams(dp(8)));

        screenSleepDelayBtn = makeButton(14, 11);
        screenSleepDelayBtn.setOnClickListener(v -> {
            int cur = Prefs.getScreenSleepDelaySec(this);
            int next = SLEEP_DELAYS[0];
            for (int i = 0; i < SLEEP_DELAYS.length; i++) {
                if (SLEEP_DELAYS[i] == cur) {
                    next = SLEEP_DELAYS[(i + 1) % SLEEP_DELAYS.length];
                    break;
                }
            }
            Prefs.setScreenSleepDelaySec(this, next);
            UtilitiesAccessibilityService.onSettingsChanged(this);
            refresh();
        });
        root.addView(screenSleepDelayBtn, btnParams(dp(12)));

        root.addView(makeSectionHeader("Wi-Fi Sleep"));

        wifiToggleBtn = makeButton(14, 11);
        wifiToggleBtn.setOnClickListener(v -> {
            Prefs.setEnabled(this, !Prefs.isEnabled(this));
            WifiSleepService.syncState(this);
            refresh();
        });
        root.addView(wifiToggleBtn, btnParams(dp(8)));

        delayBtn = makeButton(14, 11);
        delayBtn.setOnClickListener(v -> {
            int cur = Prefs.getDelaySec(this);
            int next = DELAYS[0];
            for (int i = 0; i < DELAYS.length; i++) {
                if (DELAYS[i] == cur) {
                    next = DELAYS[(i + 1) % DELAYS.length];
                    break;
                }
            }
            Prefs.setDelaySec(this, next);
            refresh();
        });
        root.addView(delayBtn, btnParams(dp(8)));

        chargingBtn = makeButton(14, 11);
        chargingBtn.setOnClickListener(v -> {
            Prefs.setKeepOnCharging(this, !Prefs.isKeepOnCharging(this));
            refresh();
        });
        root.addView(chargingBtn, btnParams(dp(12)));

        lastEventView = new TextView(this);
        lastEventView.setTextColor(Color.BLACK);
        lastEventView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        root.addView(lastEventView);

        scroll.addView(root);
        return scroll;
    }

    private interface IntSetter { void set(int v); }

    private EditText addPresetColumn(LinearLayout parent, String labelText, IntSetter setter, int rightMargin) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        TextView label = new TextView(this);
        label.setText(labelText);
        label.setTextColor(Color.BLACK);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setGravity(Gravity.CENTER);
        label.setPadding(0, 0, 0, dp(4));
        col.addView(label);

        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setImeOptions(EditorInfo.IME_ACTION_DONE);
        et.setFilters(new InputFilter[]{new InputFilter.LengthFilter(3)});
        et.setTextColor(Color.BLACK);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        et.setTypeface(Typeface.DEFAULT_BOLD);
        et.setGravity(Gravity.CENTER);
        et.setPadding(dp(8), dp(10), dp(8), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setStroke(dp(2), Color.BLACK);
        bg.setCornerRadius(dp(6));
        et.setBackground(bg);

        et.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override
            public void afterTextChanged(Editable s) {
                String str = s.toString().trim();
                if (str.isEmpty()) return;
                try {
                    int val = Integer.parseInt(str);
                    if (val >= 1 && val <= 255) {
                        setter.set(val);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        });
        et.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus) {
                commitOne(et, setter);
            }
        });

        col.addView(et, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        colLp.rightMargin = rightMargin;
        parent.addView(col, colLp);
        return et;
    }

    private void commitInputs() {
        commitOne(offInput, v -> Prefs.setBrightOff(this, v));
        commitOne(lowInput, v -> Prefs.setBrightLow(this, v));
        commitOne(highInput, v -> Prefs.setBrightHigh(this, v));
    }

    private void commitOne(EditText et, IntSetter setter) {
        if (et == null) return;
        String str = et.getText().toString().trim();
        int val;
        try {
            val = Prefs.clampBrightness(Integer.parseInt(str));
        } catch (NumberFormatException e) {
            return;
        }
        setter.set(val);
        String clampedStr = String.valueOf(val);
        if (!clampedStr.equals(str)) {
            et.setText(clampedStr);
        }
    }

    private TextView makeSectionHeader(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.BLACK);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(10), 0, dp(8));
        return tv;
    }

    private TextView makeButton(int textSp, int vPadDp) {
        TextView tv = new TextView(this);
        tv.setTextColor(Color.BLACK);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(10), dp(vPadDp), dp(10), dp(vPadDp));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setStroke(dp(2), Color.BLACK);
        bg.setCornerRadius(dp(6));
        tv.setBackground(bg);
        return tv;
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

    private void refresh() {
        boolean wifiEnabled = Prefs.isEnabled(this);
        int delay = Prefs.getDelaySec(this);
        boolean keepCharging = Prefs.isKeepOnCharging(this);
        boolean screenSleepEnabled = Prefs.isBacklightTimeoutEnabled(this);
        int sleepDelay = Prefs.getScreenSleepDelaySec(this);

        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        boolean wifiOn = wm != null && wm.isWifiEnabled();
        int curBright = BrightnessHelper.get(this);

        statusView.setText("Wi-Fi: " + (wifiOn ? "ON" : "OFF")
                + "  •  Brightness: " + curBright + "/255");

        boolean canWrite = BrightnessHelper.canWrite(this);
        permWriteBtn.setVisibility(canWrite ? View.GONE : View.VISIBLE);
        permWriteBtn.setText("Grant Modify System Settings");

        boolean a11yOn = UtilitiesAccessibilityService.isRunning();
        permA11yBtn.setVisibility(a11yOn ? View.GONE : View.VISIBLE);
        permA11yBtn.setText("Enable Utilities Accessibility Service");

        styleToggle(fileTransferBtn, FileTransferService.isRunning(),
                "File Transfer: ACTIVE",
                "File Transfer");

        if (!offInput.hasFocus()) offInput.setText(String.valueOf(Prefs.getBrightOff(this)));
        if (!lowInput.hasFocus()) lowInput.setText(String.valueOf(Prefs.getBrightLow(this)));
        if (!highInput.hasFocus()) highInput.setText(String.valueOf(Prefs.getBrightHigh(this)));

        styleToggle(screenSleepBtn, screenSleepEnabled,
                "Screen Sleep: ON",
                "Screen Sleep: OFF");

        String sleepDelayLabel = (sleepDelay > 60 && sleepDelay % 60 == 0)
                ? (sleepDelay / 60) + "m"
                : sleepDelay + "s";
        screenSleepDelayBtn.setText("Screen sleep delay: " + sleepDelayLabel);

        styleToggle(wifiToggleBtn, wifiEnabled,
                "Wi-Fi Sleep: ACTIVE",
                "Wi-Fi Sleep: PAUSED");

        delayBtn.setText("Wi-Fi off delay: " + (delay == 0 ? "Immediate" : delay + "s"));
        chargingBtn.setText("Keep Wi-Fi on while charging: " + (keepCharging ? "ON" : "OFF"));
        lastEventView.setText("Last Wi-Fi event: " + Prefs.getLastEvent(this));
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
