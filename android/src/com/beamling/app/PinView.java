package com.beamling.app;

import android.content.Context;
import android.graphics.Color;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 四位投屏码输入：4 个大号数字格 + 透明覆盖 EditText（承接系统键盘/输入法），
 * 自动过滤非数字、最多 4 位；聚焦格高亮、填满变主题色、出错变红。
 */
public class PinView extends FrameLayout {
    public interface Listener {
        void onPinChanged(String pin);
        void onPinComplete(String pin);
    }

    private final TextView[] boxes = new TextView[4];
    private final EditText input;
    private final Context ctx;
    private String pin = "";
    private boolean error = false;
    private boolean updating = false;
    private Listener listener;

    public PinView(Context c) {
        super(c);
        ctx = c;
        setClickable(true);
        setFocusable(true);

        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < 4; i++) {
            TextView b = new TextView(c);
            b.setGravity(Gravity.CENTER);
            b.setTextSize(26);
            b.setTypeface(Ui.typeface(Ui.W_MONO_BOLD));
            b.setIncludeFontPadding(false);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, Ui.dp(c, 58), 1f);
            if (i > 0) lp.setMargins(Ui.dp(c, 10), 0, 0, 0);
            row.addView(b, lp);
            boxes[i] = b;
        }
        addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        input = new EditText(c);
        input.setBackgroundColor(Color.TRANSPARENT);
        input.setTextColor(Color.TRANSPARENT);
        input.setCursorVisible(false);
        input.setSingleLine(true);
        input.setMaxLines(1);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        input.setPadding(0, 0, 0, 0);
        input.setTextSize(24);
        addView(input, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override
            public void afterTextChanged(Editable s) {
                if (updating) return;
                String raw = s.toString();
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < raw.length() && sb.length() < 4; i++) {
                    char ch = raw.charAt(i);
                    if (ch >= '0' && ch <= '9') sb.append(ch);
                }
                String clean = sb.toString();
                if (!clean.equals(raw)) {
                    updating = true;
                    input.setText(clean);
                    input.setSelection(clean.length());
                    updating = false;
                }
                applyPin(clean, true);
            }
        });
        input.setOnFocusChangeListener(new OnFocusChangeListener() {
            @Override
            public void onFocusChange(android.view.View v, boolean hasFocus) {
                paintBoxes();
            }
        });
        // 点任意位置都聚焦输入
        setOnClickListener(new OnClickListener() {
            @Override public void onClick(android.view.View v) { input.requestFocus(); }
        });
        input.setOnClickListener(new OnClickListener() {
            @Override public void onClick(android.view.View v) { input.requestFocus(); }
        });
        paintBoxes();
    }

    private void applyPin(String clean, boolean notify) {
        boolean changed = !pin.equals(clean);
        pin = clean;
        if (error && changed) error = false;
        paintBoxes();
        if (!notify || listener == null) return;
        if (changed) {
            listener.onPinChanged(pin);
            if (pin.length() == 4) listener.onPinComplete(pin);
        }
    }

    private void paintBoxes() {
        boolean focused = input.hasFocus();
        for (int i = 0; i < 4; i++) {
            boolean filled = i < pin.length();
            boxes[i].setText(filled ? String.valueOf(pin.charAt(i)) : "");
            if (error) {
                boxes[i].setTextColor(filled ? Ui.DANGER : Ui.SUB);
                boxes[i].setBackground(Ui.roundStroke(ctx, Ui.DANGER_BG, 13, 1.5f, Ui.DANGER));
            } else if (filled) {
                boxes[i].setTextColor(Ui.TEXT);
                boxes[i].setBackground(Ui.roundStroke(ctx, Ui.ACCENT_TINT, 13, 1.5f, Ui.ACCENT));
            } else if (focused && i == pin.length()) {
                boxes[i].setTextColor(Ui.TEXT);
                boxes[i].setBackground(Ui.roundStroke(ctx, Ui.CARD2, 13, 1.8f, Ui.ACCENT));
            } else {
                boxes[i].setTextColor(Ui.MUTED);
                boxes[i].setBackground(Ui.roundStroke(ctx, Ui.CARD2, 13, 1f, Ui.STROKE));
            }
        }
    }

    public void setListener(Listener l) { listener = l; }

    public String getPin() { return pin; }

    public void setError(boolean err) {
        error = err;
        paintBoxes();
    }

    public boolean isError() { return error; }

    public void setPin(String p) {
        StringBuilder sb = new StringBuilder();
        if (p != null) {
            for (int i = 0; i < p.length() && sb.length() < 4; i++) {
                char ch = p.charAt(i);
                if (ch >= '0' && ch <= '9') sb.append(ch);
            }
        }
        updating = true;
        input.setText(sb.toString());
        input.setSelection(input.getText().length());
        updating = false;
        applyPin(sb.toString(), false);
    }

    public void clear() {
        updating = true;
        input.setText("");
        updating = false;
        error = false;
        applyPin("", false);
    }

    public void focusInput() {
        input.requestFocus();
        try {
            android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager)
                    ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        } catch (Exception ignore) { }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        try {
            android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager)
                    ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
        } catch (Exception ignore) { }
    }
}
