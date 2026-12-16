package com.epod.utilities;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.text.TextUtils;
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
    private TextView notifLogSubtitle;

    private final FileTransferService.Listener ftListener = this::refresh;
    private final Runnable notifListener = this::refresh;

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
        UtilitiesNotificationListener.addListener(notifListener);
        refresh();
    }

    @Override
    protected void onPause() {
        FileTransferService.removeListener(ftListener);
        UtilitiesNotificationListener.removeListener(notifListener);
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

        TextView title = UiKit.makeText(this, UiKit.FONT_DISPLAY, true);
        title.setText("Utilities");
        root.addView(title);

        statusView = UiKit.makeText(this, UiKit.FONT_BODY, false);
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

        // Row 3: Full-width Notification Log card
        LinearLayout notifCard = new LinearLayout(this);
        notifCard.setOrientation(LinearLayout.HORIZONTAL);
        notifCard.setGravity(Gravity.CENTER_VERTICAL);
        notifCard.setMinimumHeight(UiKit.dp(this, 68));
        notifCard.setPadding(UiKit.dp(this, 14), UiKit.dp(this, 10), UiKit.dp(this, 14), UiKit.dp(this, 10));
        notifCard.setBackground(UiKit.makeBorderBox(this, 8));
        notifCard.setOnClickListener(v ->
                startActivity(new Intent(this, NotificationLogActivity.class)));

        ImageView notifIcon = new ImageView(this);
        notifIcon.setImageResource(R.drawable.ic_notifications);
        notifIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int notifIconSize = UiKit.dp(this, 28);
        LinearLayout.LayoutParams nIconLp = new LinearLayout.LayoutParams(notifIconSize, notifIconSize);
        nIconLp.rightMargin = UiKit.dp(this, 12);
        notifCard.addView(notifIcon, nIconLp);

        LinearLayout notifTextCol = new LinearLayout(this);
        notifTextCol.setOrientation(LinearLayout.VERTICAL);
        TextView notifTitle = UiKit.makeText(this, UiKit.FONT_HEADING, true);
        notifTitle.setText("Notification Log");
        notifTextCol.addView(notifTitle);

        notifLogSubtitle = UiKit.makeText(this, UiKit.FONT_CAPTION, false);
        LinearLayout.LayoutParams nSubLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nSubLp.topMargin = UiKit.dp(this, 2);
        notifTextCol.addView(notifLogSubtitle, nSubLp);

        notifCard.addView(notifTextCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout.LayoutParams notifLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        notifLp.topMargin = gap;
        root.addView(notifCard, notifLp);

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
        fileTransferTile.subtitle.setText(ftRunning ? "ON" : "OFF");
        if (ftRunning) {
            fileTransferTile.icon.setColorFilter(Color.WHITE);
        } else {
            fileTransferTile.icon.clearColorFilter();
        }

        quickBrightnessTile.subtitle.setText(Prefs.isQuickBrightnessEnabled(this) ? "ON" : "OFF");
        screenSleepTile.subtitle.setText(Prefs.isBacklightTimeoutEnabled(this) ? "ON" : "OFF");
        wifiSleepTile.subtitle.setText(Prefs.isEnabled(this) ? "ON" : "OFF");

        boolean logEnabled = Prefs.isNotificationLogEnabled(this);
        if (!logEnabled) {
            notifLogSubtitle.setText("OFF");
        } else if (!UtilitiesNotificationListener.isAccessGranted(this)) {
            notifLogSubtitle.setText("Grant Access");
        } else {
            NotificationLogStore store = UtilitiesNotificationListener.getStore(this);
            int total = store.getTotalCount();
            int pings = store.getAlertingCount();
            if (pings > 0) {
                notifLogSubtitle.setText("ON • " + total + " logged (" + pings
                        + (pings == 1 ? " ping)" : " pings)"));
            } else {
                notifLogSubtitle.setText("ON • " + total + " logged");
            }
        }
    }

    private static final class SquareTileLayout extends LinearLayout {
        final ImageView icon;
        final TextView title;
        final TextView subtitle;

        SquareTileLayout(Context ctx, int iconRes, String titleText) {
            super(ctx);
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER);
            int pad = UiKit.dp(ctx, 6);
            setPadding(pad, pad, pad, pad);
            setBackground(UiKit.makeBorderBox(ctx, 8));

            icon = new ImageView(ctx);
            icon.setImageResource(iconRes);
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int iconSize = UiKit.dp(ctx, 28);
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(iconSize, iconSize);
            iconLp.bottomMargin = UiKit.dp(ctx, 4);
            addView(icon, iconLp);

            title = UiKit.makeText(ctx, UiKit.FONT_HEADING, true);
            title.setText(titleText);
            title.setGravity(Gravity.CENTER);
            title.setMaxLines(1);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setAutoSizeTextTypeUniformWithConfiguration(
                    11, UiKit.FONT_HEADING, 1, TypedValue.COMPLEX_UNIT_DIP);
            addView(title, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            subtitle = UiKit.makeText(ctx, UiKit.FONT_CAPTION, false);
            subtitle.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            subLp.topMargin = UiKit.dp(ctx, 2);
            addView(subtitle, subLp);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            int width = getMeasuredWidth();
            int height = Math.max(width, getMeasuredHeight());
            if (height != getMeasuredHeight()) {
                super.onMeasure(
                        MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
            }
        }
    }
}
