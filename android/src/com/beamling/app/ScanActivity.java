package com.beamling.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.hardware.Camera;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;


import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 应用内扫码：Camera1 预览 + ZXing core 解码（纯代码界面，零 AndroidX 依赖）。
 * 扫到二维码后把文本通过 {@link #EXTRA_RESULT} 返回给 SenderActivity 解析。
 */
public class ScanActivity extends Activity implements SurfaceHolder.Callback, Camera.PreviewCallback {
    private static final String TAG = "BeamlingS";
    public static final String EXTRA_RESULT = "scan_result";
    private static final int REQ_CAMERA = 201;

    private SurfaceView previewView;
    private OverlayView overlay;
    private TextView hintView;
    private SurfaceHolder holder;
    private boolean hasSurface = false;
    private Camera camera;
    private int previewW = 1280, previewH = 720;
    private int rotationDegrees = 90;
    private boolean cameraFacingFront = false;
    private boolean scanning = false;
    private boolean found = false;

    private final Handler main = new Handler(Looper.getMainLooper());
    private ExecutorService worker;
    private final AtomicBoolean decoding = new AtomicBoolean(false);
    private long lastSubmit = 0L;
    private QrDecoder qrDecoder;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(0xFF05080F);

        worker = Executors.newSingleThreadExecutor();
        qrDecoder = new QrDecoder();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF05080F);

        previewView = new SurfaceView(this);
        holder = previewView.getHolder();
        holder.addCallback(this);
        root.addView(previewView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        overlay = new OverlayView(this);
        root.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 顶部栏：标题 + 取消
        LinearLayout top = Ui.row(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 10));
        TextView title = Ui.text(this, "扫码投屏", 17, Color.WHITE, Ui.W_BOLD);
        top.addView(title);
        top.addView(new View(this), Ui.lpWeight(0, 1f));
        TextView cancel = Ui.text(this, "取消", 13, 0xFFE2ECFF, Ui.W_MED);
        cancel.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        cancel.setBackground(Ui.ripple(this, Ui.roundStroke(this, 0x660B1524, 100, 1, 0x66FFFFFF), 100, 0x33FFFFFF));
        cancel.setClickable(true);
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        top.addView(cancel);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        root.addView(top, tlp);

        // 底部提示
        hintView = Ui.text(this, "对准投影仪等待页上的二维码\n识别后会自动填入投影仪与投屏码并开始投屏", 13, 0xFFD7E2F5, Ui.W_REG);
        hintView.setGravity(Gravity.CENTER);
        hintView.setLineSpacing(Ui.dp(this, 4), 1f);
        hintView.setShadowLayer(6f, 0f, 1f, 0xCC000000);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hlp.bottomMargin = Ui.dp(this, 64);
        hlp.leftMargin = Ui.dp(this, 24);
        hlp.rightMargin = Ui.dp(this, 24);
        root.addView(hintView, hlp);

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        scanning = true;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        } else {
            tryOpenCamera();
        }
    }

    @Override
    protected void onPause() {
        scanning = false;
        releaseCamera();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if (worker != null) worker.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CAMERA) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            tryOpenCamera();
        } else {
            hintView.setText("未授权相机，无法扫码\n请返回改用「手动输入 IP」与投屏码");
        }
    }

    // ---------- Camera ----------
    @Override
    public void surfaceCreated(SurfaceHolder h) {
        hasSurface = true;
        tryOpenCamera();
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int format, int width, int height) { }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        hasSurface = false;
        releaseCamera();
    }

    private void tryOpenCamera() {
        if (camera != null || !hasSurface || !scanning) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        Camera cam = null;
        int camId = -1;
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            int n = Camera.getNumberOfCameras();
            for (int i = 0; i < n; i++) {
                Camera.getCameraInfo(i, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) { camId = i; break; }
            }
            if (camId < 0 && n > 0) camId = 0;
            if (camId < 0) throw new RuntimeException("no camera");
            cam = Camera.open(camId);
            if (cam == null) throw new RuntimeException("open failed");
            Camera.getCameraInfo(camId, info);
            cameraFacingFront = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT;
            rotationDegrees = cameraFacingFront ? (360 - info.orientation) % 360 : info.orientation;

            Camera.Parameters p = cam.getParameters();
            if (p == null) p = cam.getParameters();
            choosePreviewSize(p);
            if (p != null) {
                p.setPreviewSize(previewW, previewH);
                List<String> modes = p.getSupportedFocusModes();
                if (modes != null) {
                    if (modes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                        p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                    } else if (modes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                        p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
                    } else if (modes.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
                        p.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
                    }
                }
                try { cam.setParameters(p); } catch (Exception ignore) { }
            }
            cam.setDisplayOrientation(cameraFacingFront ? (360 - info.orientation) % 360 : info.orientation);
            cam.setPreviewDisplay(holder);
            cam.setPreviewCallback(this);
            cam.startPreview();
            camera = cam;
            Log.i(TAG, "scanner camera opened " + previewW + "x" + previewH + " rot=" + rotationDegrees);
        } catch (Exception e) {
            Log.w(TAG, "open scanner camera failed", e);
            try { if (cam != null) cam.release(); } catch (Exception ignore) { }
            camera = null;
            hintView.setText("无法打开相机：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())
                    + "\n请返回改用「手动输入 IP」与投屏码");
        }
    }

    private void choosePreviewSize(Camera.Parameters p) {
        try {
            List<Camera.Size> sizes = p.getSupportedPreviewSizes();
            if (sizes == null || sizes.isEmpty()) return;
            Camera.Size best = null;
            long bestScore = Long.MAX_VALUE;
            for (Camera.Size s : sizes) {
                if (s.width < 640 || s.height < 480) continue;
                if ((long) s.width * s.height > 1920L * 1080L) continue;
                long aspectPenalty = Math.abs((long) s.width * 9 - (long) s.height * 16) * 400L;
                long areaPenalty = Math.abs((long) s.width * s.height - 1280L * 720L);
                long score = aspectPenalty + areaPenalty;
                if (score < bestScore) {
                    bestScore = score;
                    best = s;
                }
            }
            if (best == null) {
                for (Camera.Size s : sizes) {
                    long score = Math.abs((long) s.width * s.height - 1280L * 720L);
                    if (score < bestScore) { bestScore = score; best = s; }
                }
            }
            if (best != null) {
                previewW = best.width;
                previewH = best.height;
            }
        } catch (Exception ignore) { }
    }

    private void releaseCamera() {
        Camera cam = camera;
        camera = null;
        if (cam != null) {
            try { cam.setPreviewCallback(null); } catch (Exception ignore) { }
            try { cam.stopPreview(); } catch (Exception ignore) { }
            try { cam.release(); } catch (Exception ignore) { }
        }
        decoding.set(false);
    }

    // ---------- Decode ----------
    @Override
    public void onPreviewFrame(byte[] data, Camera cam) {
        if (!scanning || found || data == null || cam == null) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastSubmit < 130 || decoding.get()) return;
        int w = previewW, h = previewH;
        if (data.length < w * h) return;
        lastSubmit = now;
        decoding.set(true);
        final byte[] y = new byte[w * h];
        System.arraycopy(data, 0, y, 0, w * h);
        final int rot = rotationDegrees;
        worker.execute(new Runnable() {
            @Override public void run() {
                try {
                    final String text = qrDecoder.decode(y, w, h, rot);
                    if (text != null && !text.isEmpty()) {
                        main.post(new Runnable() {
                            @Override public void run() { onFound(text); }
                        });
                    }
                } catch (Exception ignore) {
                    // 继续下一帧
                } finally {
                    decoding.set(false);
                }
            }
        });
    }

    private void onFound(String text) {
        if (found) return;
        found = true;
        scanning = false;
        releaseCamera();
        Intent out = new Intent();
        out.putExtra(EXTRA_RESULT, text);
        setResult(RESULT_OK, out);
        finish();
    }

    // ---------- 取景框遮罩 ----------
    private final class OverlayView extends View {
        private final Paint dim = new Paint();
        private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bracket = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        OverlayView(Context c) {
            super(c);
            dim.setColor(0xA6060B14);
            border.setStyle(Paint.Style.STROKE);
            border.setStrokeWidth(Ui.dp(c, 1.5f));
            border.setColor(0x55FFFFFF);
            bracket.setStyle(Paint.Style.STROKE);
            bracket.setStrokeWidth(Ui.dp(c, 3.2f));
            bracket.setStrokeCap(Paint.Cap.ROUND);
            bracket.setColor(Ui.ACCENT);
            // 取景框几何与 overlay 保持一致，供 onDraw 使用
        }

        private void frameRect(int w, int h) {
            int side = Math.min((int) (w * 0.72f), (int) (h * 0.46f));
            int cx = w / 2;
            int cy = (int) (h * 0.43f);
            rect.set(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            frameRect(w, h);
            float l = rect.left, t = rect.top, r = rect.right, b = rect.bottom;
            // 四周压暗，中间留透明取景框
            canvas.drawRect(0, 0, w, t, dim);
            canvas.drawRect(0, b, w, h, dim);
            canvas.drawRect(0, t, l, b, dim);
            canvas.drawRect(r, t, w, b, dim);
            float rad = Ui.dp(getContext(), 10);
            canvas.drawRoundRect(rect, rad, rad, border);
            // 四角高亮括号
            float len = Math.min(r - l, b - t) * 0.15f;
            canvas.drawLine(l, t + len, l, t, bracket);
            canvas.drawLine(l, t, l + len, t, bracket);
            canvas.drawLine(r - len, t, r, t, bracket);
            canvas.drawLine(r, t, r, t + len, bracket);
            canvas.drawLine(l, b - len, l, b, bracket);
            canvas.drawLine(l, b, l + len, b, bracket);
            canvas.drawLine(r - len, b, r, b, bracket);
            canvas.drawLine(r, b, r, b - len, bracket);
        }
    }
}
