package com.beamling.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.View;

/**
 * 深空环境光背景：静态绘制（不跑动画、不耗帧）——左上品牌蓝晕、右下紫色晕、极淡点阵纹理。
 * 重绘只发生在尺寸变化时；替代纯色底，给 UI 提供纵深与品牌感。
 */
public class BackdropView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private RadialGradient gBlue, gViolet, gTeal;
    private float dotGap = 0f;

    public BackdropView(Context c) {
        super(c);
        paint.setDither(true);
        dotGap = Ui.dp(c, 28);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        float m = Math.max(w, h);
        gBlue = new RadialGradient(w * 0.10f, h * 0.02f, m * 0.82f,
                new int[]{0x554C8DFF, 0x264C8DFF, 0x00070B13},
                new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP);
        gViolet = new RadialGradient(w * 0.96f, h * 0.94f, m * 0.88f,
                new int[]{0x407C5CFF, 0x1A7C5CFF, 0x00070B13},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        gTeal = new RadialGradient(w * 0.78f, h * 0.16f, m * 0.45f,
                new int[]{0x1F22D3EE, 0x00070B13},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        canvas.drawColor(Ui.BG);
        if (gBlue != null) {
            paint.setShader(gBlue);
            canvas.drawRect(0, 0, w, h, paint);
            paint.setShader(gViolet);
            canvas.drawRect(0, 0, w, h, paint);
            paint.setShader(gTeal);
            canvas.drawRect(0, 0, w, h, paint);
            paint.setShader(null);
        }
        // 极淡点阵：给大屏一点点“科技纸面”质感
        paint.setColor(0x0AFFFFFF);
        float gap = dotGap > 0 ? dotGap : 80f;
        for (float y = gap * 0.5f; y < h; y += gap) {
            for (float x = gap * 0.5f; x < w; x += gap) {
                canvas.drawCircle(x, y, 1.1f, paint);
            }
        }
    }
}
