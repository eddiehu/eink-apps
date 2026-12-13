package com.epod.utilities;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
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

/**
 * Stage 2 config screen for Quick Brightness (Off / Low / High values).
 */
public class QuickBrightnessActivity extends Activity {
    private TextView statusView;
    private TextView permWriteBtn;
    private TextView permA11yBtn;
    private TextView quickBrightnessBtn;
    private EditText offInput;
    private EditText lowInput;
    private EditText highInput;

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

    @Override
    protected void onPause() {
        commitInputs();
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
        root.setPadding(pad, UiKit.dp(this, 14), pad, UiKit.dp(this, 20));
        root.setFocusableInTouchMode(true);

        root.addView(UiKit.makeTopBar(this, "Quick Brightness"));

        statusView = new TextView(this);
        statusView.setTextColor(Color.BLACK);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusView.setPadding(0, UiKit.dp(this, 8), 0, UiKit.dp(this, 6));
        root.addView(statusView);

        TextView hintView = new TextView(this);
        hintView.setText("Long-press physical Back (~350 ms) anywhere to open the Off / Low / High brightness sheet.");
        hintView.setTextColor(Color.BLACK);
        hintView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        hintView.setPadding(0, 0, 0, UiKit.dp(this, 12));
        root.addView(hintView);

        permWriteBtn = UiKit.makeWriteSettingsButton(this);
        root.addView(permWriteBtn, UiKit.btnParams(this, 8));

        permA11yBtn = UiKit.makeA11ySettingsButton(this);
        root.addView(permA11yBtn, UiKit.btnParams(this, 12));

        quickBrightnessBtn = UiKit.makeButton(this, 14, 11);
        quickBrightnessBtn.setOnClickListener(v -> {
            Prefs.setQuickBrightnessEnabled(this, !Prefs.isQuickBrightnessEnabled(this));
            UtilitiesAccessibilityService.onSettingsChanged(this);
            refresh();
        });
        root.addView(quickBrightnessBtn, UiKit.btnParams(this, 12));

        LinearLayout presetsRow = new LinearLayout(this);
        presetsRow.setOrientation(LinearLayout.HORIZONTAL);
        offInput = addPresetColumn(presetsRow, "Off",
                v -> Prefs.setBrightOff(this, v), UiKit.dp(this, 8));
        lowInput = addPresetColumn(presetsRow, "Low",
                v -> Prefs.setBrightLow(this, v), UiKit.dp(this, 8));
        highInput = addPresetColumn(presetsRow, "High",
                v -> Prefs.setBrightHigh(this, v), 0);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        prLp.bottomMargin = UiKit.dp(this, 8);
        root.addView(presetsRow, prLp);

        TextView rangeHint = new TextView(this);
        rangeHint.setText("Values: 1 (off) – 255 (max)");
        rangeHint.setTextColor(Color.BLACK);
        rangeHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        root.addView(rangeHint);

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
        label.setPadding(0, 0, 0, UiKit.dp(this, 4));
        col.addView(label);

        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setImeOptions(EditorInfo.IME_ACTION_DONE);
        et.setFilters(new InputFilter[]{new InputFilter.LengthFilter(3)});
        et.setTextColor(Color.BLACK);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        et.setTypeface(Typeface.DEFAULT_BOLD);
        et.setGravity(Gravity.CENTER);
        et.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 10), UiKit.dp(this, 8), UiKit.dp(this, 10));
        et.setBackground(UiKit.makeBorderBox(this, 6));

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

    private void refresh() {
        int curBright = BrightnessHelper.get(this);
        statusView.setText("Current brightness: " + curBright + "/255");

        UiKit.refreshPermissionButtons(this, permWriteBtn, permA11yBtn);
        UiKit.styleToggle(quickBrightnessBtn, Prefs.isQuickBrightnessEnabled(this),
                "Quick Brightness: ON",
                "Quick Brightness: OFF");

        if (!offInput.hasFocus()) offInput.setText(String.valueOf(Prefs.getBrightOff(this)));
        if (!lowInput.hasFocus()) lowInput.setText(String.valueOf(Prefs.getBrightLow(this)));
        if (!highInput.hasFocus()) highInput.setText(String.valueOf(Prefs.getBrightHigh(this)));
    }
}
