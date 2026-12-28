package com.epod.utilities;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Shared pure-monochrome E-Ink UI building blocks for kompakt-utilities.
 */
final class UiKit {
    static final int FONT_DISPLAY = 30;
    static final int FONT_TITLE = 26;
    static final int FONT_HEADING = 22;
    static final int FONT_BUTTON = 20;
    static final int FONT_BODY = 18;
    static final int FONT_CAPTION = 16;
    static final int FONT_BADGE = 14;

    private UiKit() {}

    static int dp(Context ctx, int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()));
    }

    static GradientDrawable makeBorderBox(Context ctx, int cornerRadiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setStroke(dp(ctx, 2), Color.BLACK);
        bg.setCornerRadius(dp(ctx, cornerRadiusDp));
        return bg;
    }

    static TextView makeText(Context ctx, int fontSp, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setTextColor(Color.BLACK);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSp);
        if (bold) {
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return tv;
    }

    static TextView makeButton(Context ctx, int vPadDp) {
        return makeButton(ctx, FONT_BUTTON, vPadDp);
    }

    static TextView makeButton(Context ctx, int textSp, int vPadDp) {
        TextView tv = makeText(ctx, textSp, true);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(ctx, 10), dp(ctx, vPadDp), dp(ctx, 10), dp(ctx, vPadDp));
        tv.setBackground(makeBorderBox(ctx, 6));
        return tv;
    }

    static void enableAutoSize(TextView tv, int minSp, int maxSp) {
        tv.setMaxLines(1);
        tv.setAutoSizeTextTypeUniformWithConfiguration(minSp, maxSp, 1, TypedValue.COMPLEX_UNIT_SP);
    }

    static TextView makeSectionHeader(Context ctx, String text) {
        TextView tv = makeText(ctx, FONT_HEADING, true);
        tv.setText(text);
        tv.setPadding(0, dp(ctx, 10), 0, dp(ctx, 8));
        return tv;
    }

    static LinearLayout makeTopBar(Activity activity, String titleText) {
        LinearLayout topBar = new LinearLayout(activity);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);

        TextView backBtn = makeButton(activity, FONT_BUTTON, 6);
        backBtn.setText("← Back");
        backBtn.setOnClickListener(v -> activity.finish());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        backLp.rightMargin = dp(activity, 12);
        topBar.addView(backBtn, backLp);

        TextView title = makeText(activity, FONT_TITLE, true);
        title.setText(titleText);
        topBar.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        return topBar;
    }

    static LinearLayout.LayoutParams btnParams(Context ctx, int bottomMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = dp(ctx, bottomMarginDp);
        return lp;
    }

    static void styleToggle(TextView tv, boolean active, String activeText, String inactiveText) {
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

    static String formatSleepDelay(int sec) {
        return (sec > 60 && sec % 60 == 0) ? (sec / 60) + "m" : sec + "s";
    }

    static String formatWifiDelay(int sec) {
        return sec == 0 ? "Immediate" : sec + "s";
    }

    static TextView makeWriteSettingsButton(Context ctx) {
        TextView btn = makeButton(ctx, FONT_BUTTON, 10);
        btn.setText("Grant Modify System Settings");
        btn.setOnClickListener(v -> ctx.startActivity(new Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:" + ctx.getPackageName()))));
        return btn;
    }

    static TextView makeA11ySettingsButton(Context ctx) {
        TextView btn = makeButton(ctx, FONT_BUTTON, 10);
        btn.setText("Enable Utilities Accessibility Service");
        btn.setOnClickListener(v -> ctx.startActivity(
                new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        return btn;
    }

    static void refreshPermissionButtons(Context ctx, TextView permWriteBtn, TextView permA11yBtn) {
        permWriteBtn.setVisibility(BrightnessHelper.canWrite(ctx) ? View.GONE : View.VISIBLE);
        permA11yBtn.setVisibility(UtilitiesAccessibilityService.isRunning() ? View.GONE : View.VISIBLE);
    }

    static TextView makeNotificationAccessButton(Context ctx) {
        TextView btn = makeButton(ctx, FONT_BUTTON, 9);
        btn.setText("Grant Notification Access");
        btn.setOnClickListener(v -> {
            if (!startActivitySafe(ctx, new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    && !startActivitySafe(ctx, new Intent(Settings.ACTION_SETTINGS))) {
                Toast.makeText(ctx,
                        "Open Settings -> Apps -> Notification access",
                        Toast.LENGTH_LONG).show();
            }
        });
        return btn;
    }

    static void openAppNotificationSettings(Context ctx, String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return;
        }
        Intent notifIntent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName);
        if (startActivitySafe(ctx, notifIntent)) {
            return;
        }
        Intent detailsIntent = new Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + packageName));
        if (!startActivitySafe(ctx, detailsIntent)) {
            Toast.makeText(ctx, "Could not open app settings", Toast.LENGTH_SHORT).show();
        }
    }

    private static boolean startActivitySafe(Context ctx, Intent intent) {
        try {
            if (!(ctx instanceof Activity)) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            ctx.startActivity(intent);
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * Split 2-zone Wireless ADB endpoint box: copyable endpoint on the left,
     * separated by a full-height 2dp vertical divider from a beam status/trigger zone on the right.
     */
    static final class SplitEndpointBox {
        private static final long COPIED_FLASH_MS = 1500L;

        final LinearLayout container;
        private final Context context;
        private final Handler handler;
        private final TextView labelView;
        private final TextView valueView;
        private final ImageView beamView;
        private final Runnable onInteraction;
        private final Runnable onBeamClick;

        private WirelessAdbEndpointMonitor.State latestState;
        private boolean copiedFlashActive = false;
        private String lastCopiedEndpoint = null;

        private final Runnable copiedResetRunnable = new Runnable() {
            @Override
            public void run() {
                copiedFlashActive = false;
                lastCopiedEndpoint = null;
                updateLabelText();
            }
        };

        SplitEndpointBox(
                Context context,
                Handler handler,
                Runnable onInteraction,
                Runnable onBeamClick) {
            this.context = context;
            this.handler = handler;
            this.onInteraction = onInteraction;
            this.onBeamClick = onBeamClick;

            container = new LinearLayout(context);
            container.setOrientation(LinearLayout.HORIZONTAL);
            container.setGravity(Gravity.CENTER_VERTICAL);
            container.setBackground(makeBorderBox(context, 6));
            container.setPadding(0, 0, 0, 0);
            GradientDrawable dividerDrawable = new GradientDrawable();
            dividerDrawable.setColor(Color.BLACK);
            dividerDrawable.setSize(dp(context, 2), 0);
            container.setDividerDrawable(dividerDrawable);
            container.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);

            LinearLayout copyZone = new LinearLayout(context);
            copyZone.setOrientation(LinearLayout.VERTICAL);
            copyZone.setGravity(Gravity.CENTER_VERTICAL);
            copyZone.setPadding(dp(context, 10), dp(context, 8), dp(context, 8), dp(context, 8));

            labelView = new TextView(context);
            labelView.setText("IP:Port");
            labelView.setTextColor(Color.BLACK);
            labelView.setTypeface(Typeface.DEFAULT_BOLD);
            labelView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
            labelView.setMaxLines(1);
            labelView.setEllipsize(TextUtils.TruncateAt.END);
            copyZone.addView(labelView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            valueView = new TextView(context);
            valueView.setText("Disabled");
            valueView.setTextColor(Color.BLACK);
            valueView.setTypeface(Typeface.DEFAULT_BOLD);
            valueView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            valueView.setFontFeatureSettings("tnum");
            valueView.setMaxLines(1);
            valueView.setEllipsize(TextUtils.TruncateAt.END);
            copyZone.addView(valueView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            copyZone.setOnClickListener(v -> onCopyClicked());
            container.addView(copyZone, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            beamView = new ImageView(context);
            beamView.setImageResource(R.drawable.ic_beam_ready);
            beamView.setScaleType(ImageView.ScaleType.CENTER);
            beamView.setBackgroundColor(Color.TRANSPARENT);
            beamView.setPadding(dp(context, 10), dp(context, 6), dp(context, 10), dp(context, 6));
            beamView.setContentDescription("Beam IP and port");
            beamView.setVisibility(View.GONE);
            beamView.setOnClickListener(v -> onBeamClicked());
            container.addView(beamView, new LinearLayout.LayoutParams(
                    dp(context, 52), ViewGroup.LayoutParams.MATCH_PARENT));
        }

        void bind(WirelessAdbEndpointMonitor.State state) {
            this.latestState = state;
            boolean copyable = isCopyableState(state);
            if (!copyable) {
                clearCopiedFlash();
                if (state == null || !state.adbEnabled) {
                    valueView.setText("Disabled");
                } else {
                    valueView.setText(WirelessAdbPolicy.formatEndpoint(
                            state.displayIp, state.port, state.wifiConnected));
                }
                beamView.setVisibility(View.GONE);
                return;
            }

            String endpoint = state.displayIp + ":" + state.port;
            if (copiedFlashActive && !endpoint.equals(lastCopiedEndpoint)) {
                clearCopiedFlash();
            }
            valueView.setText(endpoint);

            boolean showBeam = state.adbEnabled
                    && state.beamConfigured
                    && AdbBeamPolicy.isBeamableEndpoint(state.displayIp, state.port, state.tailscaleActive);
            if (showBeam) {
                beamView.setVisibility(View.VISIBLE);
                beamView.setImageResource(resolveBeamIconRes(state, endpoint));
                beamView.setContentDescription(resolveBeamContentDescription(state, endpoint));
            } else {
                beamView.setVisibility(View.GONE);
            }
            updateLabelText();
        }

        void clearCopiedFlash() {
            handler.removeCallbacks(copiedResetRunnable);
            copiedFlashActive = false;
            lastCopiedEndpoint = null;
            updateLabelText();
        }

        private void updateLabelText() {
            if (copiedFlashActive) {
                labelView.setText("IP:Port \u00b7 Copied");
                return;
            }
            if (latestState != null && isCopyableState(latestState)) {
                String endpoint = latestState.displayIp + ":" + latestState.port;
                boolean showBeam = latestState.adbEnabled
                        && latestState.beamConfigured
                        && AdbBeamPolicy.isBeamableEndpoint(
                                latestState.displayIp, latestState.port, latestState.tailscaleActive);
                if (showBeam && latestState.beamMessage != null && !latestState.beamMessage.isEmpty()) {
                    boolean activeMsg = latestState.beamStatus == WirelessAdbEndpointMonitor.BeamStatus.BEAMING
                            || latestState.beamStatus == WirelessAdbEndpointMonitor.BeamStatus.FAILED
                            || (latestState.beamStatus == WirelessAdbEndpointMonitor.BeamStatus.BEAMED
                                    && endpoint.equals(latestState.lastBeamedEndpoint));
                    if (activeMsg) {
                        labelView.setText("IP:Port \u00b7 " + latestState.beamMessage);
                        return;
                    }
                }
            }
            labelView.setText("IP:Port");
        }

        private void onCopyClicked() {
            if (onInteraction != null) {
                onInteraction.run();
            }
            if (!isCopyableState(latestState)) {
                return;
            }
            String endpoint = latestState.displayIp + ":" + latestState.port;
            if (QuickToggleController.copyToClipboard(context, "Wireless ADB", endpoint)) {
                handler.removeCallbacks(copiedResetRunnable);
                copiedFlashActive = true;
                lastCopiedEndpoint = endpoint;
                labelView.setText("IP:Port \u00b7 Copied");
                handler.postDelayed(copiedResetRunnable, COPIED_FLASH_MS);
            }
        }

        private void onBeamClicked() {
            if (onInteraction != null) {
                onInteraction.run();
            }
            if (onBeamClick != null) {
                onBeamClick.run();
            }
        }

        private static boolean isCopyableState(
                WirelessAdbEndpointMonitor.State state) {
            return state != null
                    && state.adbEnabled
                    && WirelessAdbPolicy.isCopyableEndpoint(state.displayIp, state.port);
        }

        private static int resolveBeamIconRes(
                WirelessAdbEndpointMonitor.State state, String endpoint) {
            if (state.beamStatus == WirelessAdbEndpointMonitor.BeamStatus.BEAMING) {
                return R.drawable.ic_beam_beaming;
            }
            if (state.beamStatus == WirelessAdbEndpointMonitor.BeamStatus.BEAMED
                    && endpoint.equals(state.lastBeamedEndpoint)) {
                if (state.beamWarning) {
                    return R.drawable.ic_beam_error;
                }
                return R.drawable.ic_beam_beamed;
            }
            if (state.beamStatus == WirelessAdbEndpointMonitor.BeamStatus.FAILED) {
                return R.drawable.ic_beam_error;
            }
            return R.drawable.ic_beam_ready;
        }

        private static String resolveBeamContentDescription(
                WirelessAdbEndpointMonitor.State state, String endpoint) {
            if (state.beamStatus == WirelessAdbEndpointMonitor.BeamStatus.BEAMING) {
                return state.beamMessage.isEmpty() ? "Beaming IP and port" : state.beamMessage;
            }
            if (state.beamStatus == WirelessAdbEndpointMonitor.BeamStatus.BEAMED
                    && endpoint.equals(state.lastBeamedEndpoint)) {
                if (state.beamWarning) {
                    return "Beamed, ADB auto-connect failed. Tap to retry";
                }
                return state.beamMessage + ". Tap to beam again";
            }
            if (state.beamStatus == WirelessAdbEndpointMonitor.BeamStatus.FAILED) {
                return (state.beamMessage.isEmpty() ? "Beam failed" : state.beamMessage) + ". Tap to retry";
            }
            return "Beam IP and port";
        }
    }
}
