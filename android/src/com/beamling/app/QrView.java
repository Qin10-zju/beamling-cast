package com.beamling.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * 把 {@link QrCode} 画成白底圆角二维码（带 4 模块静区，深色模块带小圆角）。
 * 纯代码绘制，无资源依赖；默认正方形，支持任意宽度（按宽度等比）。
 */
final class QrView extends View {

    private QrCode qr;
    private final Paint dark = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint light = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF tmp = new RectF();
    private static final float QUIET = 4f; // 静区（模块数）
    private final float cornerDp;

    QrView(Context c) {
        super(c);
        dark.setColor(0xFF0A1120);
        light.setColor(Color.WHITE);
        cornerDp = 16f * c.getResources().getDisplayMetrics().density;
    }

    void setQr(QrCode q) {
        this.qr = q;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = MeasureSpec.getSize(heightMeasureSpec);
        int s = Math.min(w, h);
        if (s <= 0) s = (int) (200 * getResources().getDisplayMetrics().density);
        setMeasuredDimension(s, s);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        if (w <= 0) return;
        tmp.set(0, 0, w, w);
        canvas.drawRoundRect(tmp, cornerDp, cornerDp, light);
        if (qr == null) return;
        int n = qr.size();
        float m = w / (n + QUIET * 2f);
        float r = m * 0.22f;
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                if (!qr.isDark(x, y)) continue;
                float l = (x + QUIET) * m;
                float t = (y + QUIET) * m;
                tmp.set(l, t, l + m, t + m);
                canvas.drawRoundRect(tmp, r, r, dark);
            }
        }
    }
}
