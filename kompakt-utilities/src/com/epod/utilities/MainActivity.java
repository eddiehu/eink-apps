package com.epod.utilities;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Stage 1 home screen: non-scrolling 2x2 grid of square feature tiles.
 */
public class MainActivity extends Activity {
    private TextView statusView;
    private TextView permWriteBtn;
    private TextView permA11yBtn;

    private SquareTileLayout fileTransferTile;
    private SquareTileLayout quickBrightnessTile;
    private SquareTileLayout screenSleepTile;
    private SquareTileLayout wifiSleepTile;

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
        root.setPadding(pad, UiKit.dp(this, 16), pad, UiKit.dp(this, 16));

        TextView title = new TextView(this);
        title.setText("Utilities");
        title.setTextColor(Color.BLACK);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setTextColor(Color.BLACK);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusView.setPadding(0, UiKit.dp(this, 4), 0, UiKit.dp(this, 12));
        root.addView(statusView);

        permWriteBtn = UiKit.makeWriteSettingsButton(this);
        root.addView(permWriteBtn, UiKit.btnParams(this, 8));

        permA11yBtn = UiKit.makeA11ySettingsButton(this);
        root.addView(permA11yBtn, UiKit.btnParams(this, 12));

        int gap = UiKit.dp(this, 12);

        // Row 1: File Transfer | Quick Brightness
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);

        fileTransferTile = new SquareTileLayout(this, R.drawable.ic_file_transfer, "File Transfer");
        fileTransferTile.setOnClickListener(v ->
                startActivity(new Intent(this, FileTransferActivity.class)));
        LinearLayout.LayoutParams t1Lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        t1Lp.rightMargin = gap;
        row1.addView(fileTransferTile, t1Lp);

        quickBrightnessTile = new SquareTileLayout(this, R.drawable.ic_brightness, "Quick Brightness");
        quickBrightnessTile.setOnClickListener(v ->
                startActivity(new Intent(this, QuickBrightnessActivity.class)));
        row1.addView(quickBrightnessTile, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout.LayoutParams row1Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        row1Lp.bottomMargin = gap;
        root.addView(row1, row1Lp);

        // Row 2: Screen Sleep | Wi-Fi Sleep
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);

        screenSleepTile = new SquareTileLayout(this, R.drawable.ic_screen_sleep, "Screen Sleep");
        screenSleepTile.setOnClickListener(v ->
                startActivity(new Intent(this, ScreenSleepActivity.class)));
        LinearLayout.LayoutParams t3Lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        t3Lp.rightMargin = gap;
        row2.addView(screenSleepTile, t3Lp);

        wifiSleepTile = new SquareTileLayout(this, R.drawable.ic_wifi_sleep, "Wi-Fi Sleep");
        wifiSleepTile.setOnClickListener(v ->
                startActivity(new Intent(this, WifiSleepActivity.class)));
        row2.addView(wifiSleepTile, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        root.addView(row2, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll.addView(root);
        return scroll;
    }

    private void refresh() {
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        boolean wifiOn = wm != null && wm.isWifiEnabled();
        int curBright = BrightnessHelper.get(this);

        statusView.setText("Wi-Fi: " + (wifiOn ? "ON" : "OFF")
                + "  •  Brightness: " + curBright + "/255");

        UiKit.refreshPermissionButtons(this, permWriteBtn, permA11yBtn);

        boolean ftRunning = FileTransferService.isRunning();
        GradientDrawable ftBg = (GradientDrawable) fileTransferTile.getBackground();
        ftBg.setColor(ftRunning ? Color.BLACK : Color.WHITE);
        int ftFg = ftRunning ? Color.WHITE : Color.BLACK;
        fileTransferTile.title.setTextColor(ftFg);
        fileTransferTile.subtitle.setTextColor(ftFg);
        fileTransferTile.subtitle.setText(ftRunning ? "ACTIVE" : "Stopped");
        if (ftRunning) {
            fileTransferTile.icon.setColorFilter(Color.WHITE);
        } else {
            fileTransferTile.icon.clearColorFilter();
        }

        int off = Prefs.getBrightOff(this);
        int low = Prefs.getBrightLow(this);
        int high = Prefs.getBrightHigh(this);
        quickBrightnessTile.subtitle.setText(off + " · " + low + " · " + high);

        boolean screenSleepEnabled = Prefs.isBacklightTimeoutEnabled(this);
        int sleepDelay = Prefs.getScreenSleepDelaySec(this);
        screenSleepTile.subtitle.setText(screenSleepEnabled
                ? ("ON · " + UiKit.formatSleepDelay(sleepDelay))
                : "OFF");

        boolean wifiEnabled = Prefs.isEnabled(this);
        int delay = Prefs.getDelaySec(this);
        wifiSleepTile.subtitle.setText(wifiEnabled
                ? ("ON · " + (delay == 0 ? "Now" : delay + "s"))
                : "PAUSED");
    }

    private static final class SquareTileLayout extends LinearLayout {
        final ImageView icon;
        final TextView title;
        final TextView subtitle;

        SquareTileLayout(Context ctx, int iconRes, String titleText) {
            super(ctx);
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER);
            int pad = UiKit.dp(ctx, 10);
            setPadding(pad, pad, pad, pad);
            setBackground(UiKit.makeBorderBox(ctx, 8));

            icon = new ImageView(ctx);
            icon.setImageResource(iconRes);
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int iconSize = UiKit.dp(ctx, 36);
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(iconSize, iconSize);
            iconLp.bottomMargin = UiKit.dp(ctx, 8);
            addView(icon, iconLp);

            title = new TextView(ctx);
            title.setText(titleText);
            title.setTextColor(Color.BLACK);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setGravity(Gravity.CENTER);
            addView(title);

            subtitle = new TextView(ctx);
            subtitle.setTextColor(Color.BLACK);
            subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            subtitle.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            subLp.topMargin = UiKit.dp(ctx, 4);
            addView(subtitle, subLp);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, widthMeasureSpec);
        }
    }
}
