package com.beamling.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Beamling 统一视觉系统（v0.8.0 重做）：
 * 深空蓝黑底 + 蓝紫渐变品牌色 + 卡片/胶囊/涟漪/焦点态，全部代码绘制（不依赖 xml 资源）。
 */
final class Ui {
    // ---- 色板 ----
    static final int BG = 0xFF070B13;
    static final int CARD = 0xFF101725;
    static final int CARD_TOP = 0xFF141D2E;
    static final int CARD2 = 0xFF182235;
    static final int STROKE = 0xFF243247;
    static final int STROKE_SOFT = 0xFF182335;
    static final int TEXT = 0xFFF1F5FB;
    static final int SUB = 0xFF94A3B8;
    static final int MUTED = 0xFF64748B;
    static final int ACCENT = 0xFF4C8DFF;
    static final int ACCENT2 = 0xFF7C5CFF;
    static final int CYAN = 0xFF22D3EE;
    static final int OK = 0xFF34D399;
    static final int WARN = 0xFFFBBF24;
    static final int DANGER = 0xFFF87171;
    static final int DANGER_DEEP = 0xFFE5484D;
    static final int DANGER_BG = 0xFF2A131B;
    static final int DANGER_STROKE = 0xFF5B2430;
    static final int OK_BG = 0xFF10251F;
    static final int ACCENT_TINT = 0x224C8DFF;

    // ---- 字重 ----
    static final int W_REG = 0;
    static final int W_MED = 1;
    static final int W_BOLD = 2;
    static final int W_LIGHT = 3;
    static final int W_MONO = 4;
    static final int W_MONO_BOLD = 5;

    private Ui() { }

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    static Typeface typeface(int weight) {
        switch (weight) {
            case W_MED: return Typeface.create("sans-serif-medium", Typeface.NORMAL);
            case W_BOLD: return Typeface.create("sans-serif", Typeface.BOLD);
            case W_LIGHT: return Typeface.create("sans-serif-light", Typeface.NORMAL);
            case W_MONO: return Typeface.create("monospace", Typeface.NORMAL);
            case W_MONO_BOLD: return Typeface.create("monospace", Typeface.BOLD);
            default: return Typeface.create("sans-serif", Typeface.NORMAL);
        }
    }

    static TextView text(Context c, String s, float sp, int color, int weight) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(typeface(weight));
        t.setLineSpacing(dp(c, 3), 1f);
        t.setIncludeFontPadding(false);
        return t;
    }

    /** 老签名兼容便捷重载 */
    static TextView text(Context c, String s, float sp, int color, boolean bold) {
        return text(c, s, sp, color, bold ? W_BOLD : W_REG);
    }

    static TextView label(Context c, String s) {
        TextView t = text(c, s, 12.5f, 0xFFA3B1C6, W_MED);
        t.setLetterSpacing(0.06f);
        return t;
    }

    // ---- 形状 ----
    static GradientDrawable round(Context c, int fill, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    static GradientDrawable roundStroke(Context c, int fill, float radiusDp, float strokeDp, int stroke) {
        GradientDrawable g = round(c, fill, radiusDp);
        g.setStroke(Math.max(1, dp(c, strokeDp)), stroke);
        return g;
    }

    static GradientDrawable gradient(Context c, int start, int end, float radiusDp) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{start, end});
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    static GradientDrawable gradientV(Context c, int top, int bottom, float radiusDp, float strokeDp, int stroke) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{top, bottom});
        g.setCornerRadius(dp(c, radiusDp));
        if (strokeDp > 0) g.setStroke(Math.max(1, dp(c, strokeDp)), stroke);
        return g;
    }

    /** 圆角内容 + 圆角遮罩的涟漪 */
    static Drawable ripple(Context c, Drawable content, float maskRadiusDp, int rippleColor) {
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(dp(c, maskRadiusDp));
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    /** 遥控器 / 焦点高亮：normal + focused 两态 */
    static Drawable focusable(Drawable normal, Drawable focused) {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[]{android.R.attr.state_focused}, focused);
        d.addState(new int[]{android.R.attr.state_pressed}, focused);
        d.addState(new int[]{}, normal);
        return d;
    }

    // ---- 容器 ----
    static LinearLayout card(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        int p = dp(c, 16);
        l.setPadding(p, p, p, p);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{CARD_TOP, CARD});
        g.setCornerRadius(dp(c, 20));
        g.setStroke(Math.max(1, dp(c, 1)), STROKE_SOFT);
        l.setBackground(g);
        return l;
    }

    static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout col(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static View dot(Context c, int color, float sizeDp) {
        View v = new View(c);
        int s = dp(c, sizeDp);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        v.setBackground(g);
        v.setLayoutParams(new LinearLayout.LayoutParams(s, s));
        return v;
    }

    static TextView pill(Context c, String s, float sp, int textColor, int bg) {
        TextView t = text(c, s, sp, textColor, W_MED);
        t.setGravity(Gravity.CENTER);
        int px = dp(c, 10), py = dp(c, 5);
        t.setPadding(px, py, px, py);
        t.setBackground(round(c, bg, 100));
        return t;
    }

    // ---- 按钮 ----
    /** 主按钮：蓝→紫渐变 + 涟漪 + 投影感 */
    static TextView primaryButton(Context c, String label) {
        TextView b = text(c, label, 17, 0xFFFFFFFF, W_MED);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(c, 18), dp(c, 16), dp(c, 18), dp(c, 16));
        b.setBackground(ripple(c,
                gradientV(c, ACCENT, 0xFF6D5DF6, 16, 1, 0x33FFFFFF), 16, 0x55FFFFFF));
        b.setClickable(true);
        b.setFocusable(true);
        b.setElevation(dp(c, 3));
        return b;
    }

    static TextView secondaryButton(Context c, String label, int textColor) {
        TextView b = text(c, label, 15, textColor, W_MED);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(c, 14), dp(c, 14), dp(c, 14), dp(c, 14));
        b.setBackground(ripple(c, roundStroke(c, CARD2, 14, 1, STROKE), 14, 0x33FFFFFF));
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    static TextView dangerButton(Context c, String label) {
        TextView b = text(c, label, 16, 0xFFFFFFFF, W_MED);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(c, 16), dp(c, 16), dp(c, 16), dp(c, 16));
        b.setBackground(ripple(c,
                gradientV(c, 0xFFF87171, 0xFFDC3D43, 16, 1, 0x22FFFFFF), 16, 0x55FFFFFF));
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    // ---- 布局参数 ----
    static LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    static LinearLayout.LayoutParams lpWeight(int w, float weight) {
        return new LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.WRAP_CONTENT, weight);
    }

    static LinearLayout.LayoutParams margins(LinearLayout.LayoutParams p, int l, int t, int r, int b) {
        p.setMargins(l, t, r, b);
        return p;
    }

    static LinearLayout.LayoutParams mt(Context c, int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(c, topDp);
        return p;
    }

    static View gap(Context c, int hDp) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(c, hDp)));
        return v;
    }

    static View vline(Context c, int hDp, int color) {
        View v = new View(c);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(1, dp(c, hDp));
        p.setMargins(dp(c, 12), 0, dp(c, 12), 0);
        v.setLayoutParams(p);
        v.setBackgroundColor(color);
        return v;
    }

    /** 给卡片加可点击/可聚焦的行反馈 */
    static void clickableRow(Context c, View v) {
        v.setClickable(true);
        v.setFocusable(true);
    }
}
