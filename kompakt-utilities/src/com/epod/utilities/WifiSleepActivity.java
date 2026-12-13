package com.epod.utilities;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Stage 2 config screen for Wi-Fi Sleep automation.
 */
public class WifiSleepActivity extends Activity {
    private static final int[] DELAYS = {0, 15, 30, 60};

    private TextView statusView;
    private TextView wifiToggleBtn;
    private TextView delayBtn;
    private TextView chargingBtn;
    private TextView lastEventView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        scroll.setFillViewport(true);

        int pad = UiKit.dp(this, 16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setPadding(pad, UiKit.dp(this, 14), pad, UiKit.dp(this, 20));

        root.addView(UiKit.makeTopBar(this, "Wi-Fi Sleep"));

        statusView = new TextView(this);
        statusView.setTextColor(Color.BLACK);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        statusView.setPadding(0, UiKit.dp(this, 8), 0, UiKit.dp(this, 12));
        root.addView(statusView);

        wifiToggleBtn = UiKit.makeButton(this, 16, 11);
        wifiToggleBtn.setOnClickListener(v -> {
            Prefs.setEnabled(this, !Prefs.isEnabled(this));
            WifiSleepService.syncState(this);
            refresh();
        });
        root.addView(wifiToggleBtn, UiKit.btnParams(this, 8));

        delayBtn = UiKit.makeButton(this, 16, 11);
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
        root.addView(delayBtn, UiKit.btnParams(this, 8));

        chargingBtn = UiKit.makeButton(this, 16, 11);
        chargingBtn.setOnClickListener(v -> {
            Prefs.setKeepOnCharging(this, !Prefs.isKeepOnCharging(this));
            refresh();
        });
        root.addView(chargingBtn, UiKit.btnParams(this, 12));

        lastEventView = new TextView(this);
        lastEventView.setTextColor(Color.BLACK);
        lastEventView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        root.addView(lastEventView);

        scroll.addView(root);
        return scroll;
    }

    private void refresh() {
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        boolean wifiOn = wm != null && wm.isWifiEnabled();
        statusView.setText("Wi-Fi: " + (wifiOn ? "ON" : "OFF"));

        boolean wifiEnabled = Prefs.isEnabled(this);
        int delay = Prefs.getDelaySec(this);
        boolean keepCharging = Prefs.isKeepOnCharging(this);

        UiKit.styleToggle(wifiToggleBtn, wifiEnabled,
                "Wi-Fi Sleep: ACTIVE",
                "Wi-Fi Sleep: PAUSED");

        delayBtn.setText("Wi-Fi off delay: " + UiKit.formatWifiDelay(delay));
        chargingBtn.setText("Keep Wi-Fi on while charging: " + (keepCharging ? "ON" : "OFF"));
        lastEventView.setText("Last Wi-Fi event: " + Prefs.getLastEvent(this));
    }
}
