package com.epod.utilities;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Stage 2 config screen for Screen Sleep inactivity timeout and touch shield.
 */
public class ScreenSleepActivity extends Activity {
    private static final int[] SLEEP_DELAYS = {60, 120, 300, 600};

    private TextView permWriteBtn;
    private TextView permA11yBtn;
    private TextView screenSleepBtn;
    private TextView screenSleepDelayBtn;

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

        root.addView(UiKit.makeTopBar(this, "Screen Sleep"));

        TextView descView = new TextView(this);
        descView.setText("Dims frontlight to Off after inactivity and shows a tap-to-dismiss touch shield.");
        descView.setTextColor(Color.BLACK);
        descView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        descView.setPadding(0, UiKit.dp(this, 8), 0, UiKit.dp(this, 12));
        root.addView(descView);

        permWriteBtn = UiKit.makeWriteSettingsButton(this);
        root.addView(permWriteBtn, UiKit.btnParams(this, 8));

        permA11yBtn = UiKit.makeA11ySettingsButton(this);
        root.addView(permA11yBtn, UiKit.btnParams(this, 12));

        screenSleepBtn = UiKit.makeButton(this, 16, 11);
        screenSleepBtn.setOnClickListener(v -> {
            Prefs.setBacklightTimeoutEnabled(this, !Prefs.isBacklightTimeoutEnabled(this));
            UtilitiesAccessibilityService.onSettingsChanged(this);
            refresh();
        });
        root.addView(screenSleepBtn, UiKit.btnParams(this, 8));

        screenSleepDelayBtn = UiKit.makeButton(this, 16, 11);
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
        root.addView(screenSleepDelayBtn, UiKit.btnParams(this, 12));

        scroll.addView(root);
        return scroll;
    }

    private void refresh() {
        UiKit.refreshPermissionButtons(this, permWriteBtn, permA11yBtn);

        boolean screenSleepEnabled = Prefs.isBacklightTimeoutEnabled(this);
        int sleepDelay = Prefs.getScreenSleepDelaySec(this);

        UiKit.styleToggle(screenSleepBtn, screenSleepEnabled,
                "Screen Sleep: ON",
                "Screen Sleep: OFF");
        screenSleepDelayBtn.setText("Screen sleep delay: " + UiKit.formatSleepDelay(sleepDelay));
    }
}
