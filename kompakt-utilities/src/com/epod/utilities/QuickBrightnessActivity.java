package com.epod.utilities;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Stage 2 config screen for Quick Brightness (Off / Low / Medium / High sliders).
 */
public class QuickBrightnessActivity extends Activity {
    private static final int MAX_PROGRESS = 100;

    private TextView statusView;
    private TextView permWriteBtn;
    private TextView permA11yBtn;
    private TextView quickBrightnessBtn;
    private PresetSliderRow offRow;
    private PresetSliderRow lowRow;
    private PresetSliderRow medRow;
    private PresetSliderRow highRow;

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
        root.setPadding(pad, UiKit.dp(this, 14), pad, UiKit.dp(this, 16));

        root.addView(UiKit.makeTopBar(this, "Quick Brightness"));

        statusView = new TextView(this);
        statusView.setTextColor(Color.BLACK);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        statusView.setPadding(0, UiKit.dp(this, 8), 0, UiKit.dp(this, 6));
        root.addView(statusView);

        TextView hintView = new TextView(this);
        hintView.setText("Long-press physical Back (~350 ms) anywhere to open the Off / Low / Medium / High brightness sheet.");
        hintView.setTextColor(Color.BLACK);
        hintView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        hintView.setPadding(0, 0, 0, UiKit.dp(this, 10));
        root.addView(hintView);

        permWriteBtn = UiKit.makeWriteSettingsButton(this);
        root.addView(permWriteBtn, UiKit.btnParams(this, 8));

        permA11yBtn = UiKit.makeA11ySettingsButton(this);
        root.addView(permA11yBtn, UiKit.btnParams(this, 10));

        quickBrightnessBtn = UiKit.makeButton(this, 16, 10);
        quickBrightnessBtn.setOnClickListener(v -> {
            Prefs.setQuickBrightnessEnabled(this, !Prefs.isQuickBrightnessEnabled(this));
            UtilitiesAccessibilityService.onSettingsChanged(this);
            refresh();
        });
        root.addView(quickBrightnessBtn, UiKit.btnParams(this, 10));

        offRow = addPresetRow(root, "Off", v -> Prefs.setBrightOff(this, v));
        lowRow = addPresetRow(root, "Low", v -> Prefs.setBrightLow(this, v));
        medRow = addPresetRow(root, "Medium", v -> Prefs.setBrightMed(this, v));
        highRow = addPresetRow(root, "High", v -> Prefs.setBrightHigh(this, v));

        scroll.addView(root);
        return scroll;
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

        TextView label = new TextView(this);
        label.setText(labelText);
        label.setTextColor(Color.BLACK);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(label, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView valueView = new TextView(this);
        valueView.setTextColor(Color.BLACK);
        valueView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        valueView.setTypeface(Typeface.DEFAULT_BOLD);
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

    private void refresh() {
        int curBright = BrightnessHelper.get(this);
        statusView.setText("Current brightness: " + curBright + "/255");

        UiKit.refreshPermissionButtons(this, permWriteBtn, permA11yBtn);
        UiKit.styleToggle(quickBrightnessBtn, Prefs.isQuickBrightnessEnabled(this),
                "Quick Brightness: ON",
                "Quick Brightness: OFF");

        offRow.bind(Prefs.getBrightOff(this));
        lowRow.bind(Prefs.getBrightLow(this));
        medRow.bind(Prefs.getBrightMed(this));
        highRow.bind(Prefs.getBrightHigh(this));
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
