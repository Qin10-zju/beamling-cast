package com.beamling.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.hardware.Camera;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.InputStream;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 应用内扫码（v0.11.5 重做）：Camera1 预览 + ZXing core 解码 + 相册图片兜底。
 * 可靠性改进：
 *  - 读完实际预览尺寸（防止 setParameters 失败时仍按请求尺寸解码导致错位）；
 *  - 预览按摄像头比例居中显示（不拉伸）；复用回调缓冲与解码帧缓冲（避免每帧 1MB 分配）；
 *  - 连续/自动对焦 + 点击对焦 + 定时补焦（投影画面高亮易失焦）；
 *  - 只接受 Beamling 投屏二维码（其他二维码不退出扫码页，提示后继续扫）；
 *  - 相册识别：系统相册选二维码截图/照片，纯 Java 解码（无需 Google 服务）。
 */
public class ScanActivity extends Activity implements SurfaceHolder.Callback, Camera.PreviewCallback {
    private static final String TAG = "BeamlingS";
    public static final String EXTRA_RESULT = "scan_result";
    private static final int REQ_CAMERA = 201;
    private static final int REQ_PICK = 202;

    private FrameLayout root;
    private SurfaceView previewView;
    private OverlayView overlay;
    private TextView hintView;
    private TextView actionBtn;
    private SurfaceHolder holder;
    private boolean hasSurface = false;
    private Camera camera;
    private int previewW = 1280, previewH = 720;
    private int rotationDegrees = 90;
    private boolean cameraFacingFront = false;
    private boolean scanning = false;
    private boolean found = false;
    private String focusMode = "";
    private boolean bufferCallback = false;

    private final Handler main = new Handler(Looper.getMainLooper());
    private ExecutorService worker;
    private final AtomicBoolean decoding = new AtomicBoolean(false);
    private long lastSubmit = 0L;
    private QrDecoder qrDecoder;
    private byte[] frameCopy;
    private String lastReject = "";
    private long lastRejectAt = 0L;

    private final Runnable autoFocusTick = new Runnable() {
        @Override public void run() {
            if (!scanning || found || camera == null) return;
            safeAutoFocus();
            main.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(0xFF05080F);

        worker = Executors.newSingleThreadExecutor();
        qrDecoder = new QrDecoder();

        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF05080F);

        previewView = new SurfaceView(this);
        previewView.setBackgroundColor(Color.BLACK);
        holder = previewView.getHolder();
        holder.addCallback(this);
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        root.addView(previewView, plp);

        overlay = new OverlayView(this);
        overlay.setClickable(false);
        overlay.setFocusable(false);
        root.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 顶部栏：取消（左）· 标题（中）· 相册（右）
        LinearLayout top = Ui.row(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 10));
        TextView cancel = Ui.text(this, "‹ 取消", 13.5f, 0xFFE2ECFF, Ui.W_MED);
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        cancel.setBackground(Ui.ripple(this,
                Ui.roundStroke(this, 0xAA0B1524, 100, 1, 0x55FFFFFF), 100, 0x33FFFFFF));
        cancel.setClickable(true);
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        top.addView(cancel, new LinearLayout.LayoutParams(Ui.dp(this, 76), LinearLayout.LayoutParams.WRAP_CONTENT));
        TextView title = Ui.text(this, "扫码投屏", 17, Color.WHITE, Ui.W_BOLD);
        title.setGravity(Gravity.CENTER);
        title.setShadowLayer(6f, 0f, 1f, 0xCC000000);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        top.addView(title, tlp);
        TextView album = Ui.text(this, "相册", 13.5f, 0xFFE2ECFF, Ui.W_MED);
        album.setGravity(Gravity.CENTER);
        album.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        album.setBackground(Ui.ripple(this,
                Ui.roundStroke(this, 0xAA0B1524, 100, 1, 0x55FFFFFF), 100, 0x33FFFFFF));
        album.setClickable(true);
        album.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                pickImage();
            }
        });
        top.addView(album, new LinearLayout.LayoutParams(Ui.dp(this, 76), LinearLayout.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        root.addView(top, topLp);

        // 底部提示区：圆角半透明底 + 可选操作按钮
        LinearLayout bottom = Ui.col(this);
        bottom.setGravity(Gravity.CENTER_HORIZONTAL);
        hintView = Ui.text(this, "对准投影仪等待页上的二维码\n识别后自动填入投影仪与投屏码并开始投屏", 13, 0xFFE6EEFB, Ui.W_REG);
        hintView.setGravity(Gravity.CENTER);
        hintView.setLineSpacing(Ui.dp(this, 4), 1f);
        hintView.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 10));
        hintView.setBackground(Ui.round(this, 0xCC0A1220, 16));
        bottom.addView(hintView);

        actionBtn = Ui.text(this, "", 13, 0xFFDCE9FF, Ui.W_MED);
        actionBtn.setGravity(Gravity.CENTER);
        actionBtn.setPadding(Ui.dp(this, 18), Ui.dp(this, 10), Ui.dp(this, 18), Ui.dp(this, 10));
        actionBtn.setBackground(Ui.ripple(this,
                Ui.roundStroke(this, 0xFF223C68, 100, 1, 0xFF3E67A8), 100, 0x33FFFFFF));
        actionBtn.setClickable(true);
        actionBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        alp.topMargin = Ui.dp(this, 10);
        bottom.addView(actionBtn, alp);

        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        blp.bottomMargin = Ui.dp(this, 44);
        blp.leftMargin = Ui.dp(this, 20);
        blp.rightMargin = Ui.dp(this, 20);
        root.addView(bottom, blp);

        // 点击预览区域触发对焦（仅预览视图内，不影响按钮）
        previewView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    int gx = (int) (v.getLeft() + e.getX());
                    int gy = (int) (v.getTop() + e.getY());
                    overlay.focusRingAt(gx, gy);
                    safeAutoFocus();
                    return true;
                }
                return true;
            }
        });

        setContentView(root);
        root.post(new Runnable() {
            @Override public void run() {
                if (root != null && root.getWidth() > 0) {
                    overlay.setPreviewTop(root.getHeight());
                }
            }
        });
    }

    private void setHint(String text, boolean warn) {
        if (hintView == null) return;
        hintView.setText(text);
        hintView.setTextColor(warn ? 0xFFFCA5A5 : 0xFFE6EEFB);
    }

    private void showAction(String label, View.OnClickListener l) {
        if (actionBtn == null) return;
        actionBtn.setText(label);
        actionBtn.setOnClickListener(l);
        actionBtn.setVisibility(View.VISIBLE);
    }

    private void hideAction() {
        if (actionBtn != null) actionBtn.setVisibility(View.GONE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        found = false;
        scanning = true;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            setHint("需要相机权限才能扫码投屏\n也可以点右上角「相册」识别二维码截图", false);
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        } else {
            tryOpenCamera();
        }
    }

    @Override
    protected void onPause() {
        scanning = false;
        main.removeCallbacks(autoFocusTick);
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
            hideAction();
            setHint("对准投影仪等待页上的二维码\n识别后自动填入投影仪与投屏码并开始投屏", false);
            tryOpenCamera();
        } else {
            setHint("未授权相机，无法扫码\n可点右上角「相册」识别二维码图片，或在系统设置中授权", true);
            showAction("去系统设置开启相机权限", new View.OnClickListener() {
                @Override public void onClick(View v) {
                    try {
                        Intent si = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:" + getPackageName()));
                        si.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(si);
                    } catch (Exception ignore) { }
                }
            });
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                decodeImageUri(data.getData());
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private void pickImage() {
        try {
            Intent it = new Intent(Intent.ACTION_GET_CONTENT);
            it.setType("image/*");
            it.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(Intent.createChooser(it, "选择含二维码的图片"), REQ_PICK);
        } catch (Exception e) {
            setHint("无法打开相册：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), true);
        }
    }

    /** 相册图片识别：缩到最长边 ≤1600 的灰度 Y 平面后交给 QrDecoder（不依赖 Google 扫码服务） */
    private void decodeImageUri(final Uri uri) {
        setHint("正在识别图片中的二维码…", false);
        hideAction();
        worker.execute(new Runnable() {
            @Override public void run() {
                String text = null;
                Bitmap bmp = null;
                try {
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inJustDecodeBounds = true;
                    InputStream is0 = getContentResolver().openInputStream(uri);
                    BitmapFactory.decodeStream(is0, null, opts);
                    if (is0 != null) try { is0.close(); } catch (Exception ignore) { }
                    int sample = 1;
                    int maxSide = Math.max(opts.outWidth, opts.outHeight);
                    while (maxSide / sample > 1600) sample *= 2;
                    BitmapFactory.Options o2 = new BitmapFactory.Options();
                    o2.inSampleSize = sample;
                    o2.inPreferredConfig = Bitmap.Config.ARGB_8888;
                    InputStream is1 = getContentResolver().openInputStream(uri);
                    bmp = BitmapFactory.decodeStream(is1, null, o2);
                    if (is1 != null) try { is1.close(); } catch (Exception ignore) { }
                    if (bmp != null) {
                        int w = bmp.getWidth(), h = bmp.getHeight();
                        int[] px = new int[w * h];
                        bmp.getPixels(px, 0, w, 0, 0, w, h);
                        byte[] y = new byte[w * h];
                        for (int i = 0; i < px.length; i++) {
                            int c = px[i];
                            int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                            y[i] = (byte) ((77 * r + 150 * g + 29 * b) >> 8);
                        }
                        text = qrDecoder.decode(y, w, h, 0);
                        if (text == null) text = qrDecoder.decode(y, w, h, 90);
                        if (text == null) text = qrDecoder.decode(y, w, h, 270);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "decode image failed", t);
                } finally {
                    if (bmp != null) try { bmp.recycle(); } catch (Exception ignore) { }
                }
                final String result = text;
                main.post(new Runnable() {
                    @Override public void run() {
                        if (found) return;
                        if (result == null || result.isEmpty()) {
                            setHint("图片里没有识别到二维码\n换一张更清晰的投影仪等待页截图/照片试试", true);
                        } else {
                            onDecoded(result);
                        }
                    }
                });
            }
        });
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
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            int n = Camera.getNumberOfCameras();
            int camId = -1;
            for (int i = 0; i < n; i++) {
                Camera.getCameraInfo(i, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) { camId = i; break; }
            }
            if (camId < 0 && n > 0) camId = 0;
            if (camId < 0) throw new RuntimeException("没有可用摄像头");
            cam = Camera.open(camId);
            if (cam == null) throw new RuntimeException("打开摄像头失败");
            Camera.getCameraInfo(camId, info);
            cameraFacingFront = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT;
            rotationDegrees = cameraFacingFront ? (360 - info.orientation) % 360 : info.orientation;

            choosePreviewSize(cam);
            boolean applied = false;
            try {
                Camera.Parameters p = cam.getParameters();
                if (p != null) {
                    p.setPreviewSize(previewW, previewH);
                    focusMode = configureFocus(p);
                    try { cam.setParameters(p); applied = true; } catch (Exception ignore) { }
                }
            } catch (Exception ignore) { }
            if (!applied) {
                Camera.Parameters p2 = cam.getParameters();
                if (p2 != null) {
                    p2.setPreviewSize(previewW, previewH);
                    focusMode = configureFocus(p2);
                    cam.setParameters(p2);
                }
            }
            // 关键：以摄像头实际生效的预览尺寸为准（参数被拒/取整时防止解码宽高错位）
            try {
                Camera.Parameters actual = cam.getParameters();
                if (actual != null && actual.getPreviewSize() != null) {
                    previewW = actual.getPreviewSize().width;
                    previewH = actual.getPreviewSize().height;
                }
                if (actual != null) {
                    String fm = actual.getFocusMode();
                    if (fm != null) focusMode = fm;
                }
            } catch (Exception ignore) { }

            cam.setDisplayOrientation(rotationDegrees);
            layoutPreview();
            cam.setPreviewDisplay(holder);

            frameCopy = null;
            bufferCallback = false;
            try {
                int bufSize = previewW * previewH * 3 / 2;
                cam.setPreviewCallbackWithBuffer(this);
                for (int i = 0; i < 3; i++) cam.addCallbackBuffer(new byte[bufSize]);
                bufferCallback = true;
            } catch (Throwable t) {
                bufferCallback = false;
                cam.setPreviewCallback(this);
            }
            cam.startPreview();
            camera = cam;
            Log.i(TAG, "scanner camera opened " + previewW + "x" + previewH
                    + " rot=" + rotationDegrees + " focus=" + focusMode + " buffered=" + bufferCallback);
            // 开启后 500ms 触发一次对焦（投影画面高亮，连续对焦有时需要一次推动）
            main.removeCallbacks(autoFocusTick);
            main.postDelayed(autoFocusTick, 500);
        } catch (Exception e) {
            Log.w(TAG, "open scanner camera failed", e);
            try { if (cam != null) cam.release(); } catch (Exception ignore) { }
            camera = null;
            setHint("无法打开相机："
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())
                    + "\n可点右上角「相册」识别二维码图片", true);
            showAction("从相册选择二维码图片", new View.OnClickListener() {
                @Override public void onClick(View v) { pickImage(); }
            });
        }
    }

    private String configureFocus(Camera.Parameters p) {
        List<String> modes = null;
        try { modes = p.getSupportedFocusModes(); } catch (Exception ignore) { }
        if (modes == null) return "";
        String pick = "";
        if (modes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
            pick = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE;
        } else if (modes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
            pick = Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO;
        } else if (modes.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
            pick = Camera.Parameters.FOCUS_MODE_AUTO;
        }
        if (!pick.isEmpty()) {
            try { p.setFocusMode(pick); } catch (Exception ignore) { }
        }
        return pick;
    }

    private void safeAutoFocus() {
        Camera cam = camera;
        if (cam == null || found) return;
        try {
            cam.autoFocus(new Camera.AutoFocusCallback() {
                @Override public void onAutoFocus(boolean success, Camera c) { }
            });
        } catch (Throwable ignore) { }
    }

    private void choosePreviewSize(Camera cam) {
        try {
            Camera.Parameters p = cam.getParameters();
            if (p == null) return;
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

    /** 按预览画面宽高比居中显示（不拉伸），避免 16:9 画面被压成细长条 */
    private void layoutPreview() {
        try {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            int availW = root != null && root.getWidth() > 0 ? root.getWidth() : dm.widthPixels;
            int availH = root != null && root.getHeight() > 0 ? root.getHeight() : dm.heightPixels;
            boolean swap = rotationDegrees == 90 || rotationDegrees == 270;
            int pw = swap ? previewH : previewW;
            int ph = swap ? previewW : previewH;
            if (pw <= 0 || ph <= 0) return;
            float scale = Math.min(availW / (float) pw, availH / (float) ph);
            int vw = Math.max(1, Math.round(pw * scale));
            int vh = Math.max(1, Math.round(ph * scale));
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) previewView.getLayoutParams();
            lp.width = vw;
            lp.height = vh;
            lp.gravity = Gravity.CENTER;
            previewView.setLayoutParams(lp);
            overlay.setPreviewRect(vw, vh);
        } catch (Exception ignore) { }
    }

    private void releaseCamera() {
        main.removeCallbacks(autoFocusTick);
        Camera cam = camera;
        camera = null;
        if (cam != null) {
            try { cam.setPreviewCallback(null); } catch (Exception ignore) { }
            try { cam.setPreviewCallbackWithBuffer(null); } catch (Exception ignore) { }
            try { cam.stopPreview(); } catch (Exception ignore) { }
            try { cam.release(); } catch (Exception ignore) { }
        }
        decoding.set(false);
        frameCopy = null;
    }

    // ---------- Decode ----------
    @Override
    public void onPreviewFrame(byte[] data, Camera cam) {
        if (!scanning || found || data == null || cam == null) {
            returnPreviewBuffer(cam, data);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastSubmit < 120 || decoding.get()) {
            returnPreviewBuffer(cam, data);
            return;
        }
        final int w = previewW, h = previewH;
        if (w <= 0 || h <= 0 || data.length < w * h) {
            returnPreviewBuffer(cam, data);
            return;
        }
        if (frameCopy == null || frameCopy.length < w * h) frameCopy = new byte[w * h];
        // 先把 Y 平面拷贝到自有缓冲，再把相机缓冲还回去（避免相机复用缓冲与拷贝竞争）
        System.arraycopy(data, 0, frameCopy, 0, w * h);
        returnPreviewBuffer(cam, data);
        final byte[] y = frameCopy;
        final int rot = rotationDegrees;
        lastSubmit = now;
        decoding.set(true);
        worker.execute(new Runnable() {
            @Override public void run() {
                try {
                    String text = qrDecoder.decode(y, w, h, rot);
                    if (text != null && !text.isEmpty()) {
                        main.post(new Runnable() {
                            @Override public void run() { onDecoded(text); }
                        });
                    }
                } catch (Exception ignore) {
                } finally {
                    decoding.set(false);
                }
            }
        });
    }

    private void returnPreviewBuffer(Camera cam, byte[] data) {
        if (bufferCallback && cam != null && data != null) {
            try { cam.addCallbackBuffer(data); } catch (Throwable ignore) { }
        }
    }

    /** 主线程：校验必须是 Beamling 投屏二维码；不是则忽略并继续扫 */
    private void onDecoded(String text) {
        if (found) return;
        final ScanUtil.Parsed p = ScanUtil.parse(text);
        if (p == null || p.ip == null || p.ip.isEmpty()) {
            long now = SystemClock.uptimeMillis();
            boolean fresh = !text.equals(lastReject) || now - lastRejectAt > 2200;
            if (fresh) {
                lastReject = text;
                lastRejectAt = now;
                setHint("这不是 Beamling 投屏二维码\n请对准投影仪等待页上的二维码", true);
                if (overlay != null) overlay.pulseWarn();
            }
            return;
        }
        found = true;
        scanning = false;
        main.removeCallbacks(autoFocusTick);
        setHint("已识别投影仪 " + p.ip + " · 正在打开投屏…", false);
        hideAction();
        if (overlay != null) overlay.markSuccess();
        try { root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); } catch (Throwable ignore) { }
        // 短暂展示成功状态后返回结果（相机在 finish → onPause 时统一释放）
        main.postDelayed(new Runnable() {
            @Override public void run() {
                Intent out = new Intent();
                out.putExtra(EXTRA_RESULT, text);
                setResult(RESULT_OK, out);
                finish();
            }
        }, 260);
    }

    // ---------- 取景框遮罩 ----------
    private final class OverlayView extends View {
        private final Paint dim = new Paint();
        private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bracket = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint scanPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private boolean success = false;
        private long successAt = 0L;
        private float scanPhase = 0f;
        private boolean animating = false;
        private float focusX = -1, focusY = -1;
        private long focusAt = 0L;
        private long warnAt = 0L;
        private int previewWpx = 0, previewHpx = 0;
        private final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!isAttachedToWindowCompat()) { animating = false; return; }
                long t = SystemClock.uptimeMillis();
                scanPhase = (t % 1600L) / 1600f;
                boolean need = focusX >= 0 && t - focusAt < 520;
                if (focusX >= 0 && !need) focusX = -1;
                long wt = t - warnAt;
                if (wt > 420 && warnAt != 0) {
                    warnAt = 0;
                    if (!success) {
                        bracket.setColor(Ui.ACCENT);
                        border.setColor(0x66FFFFFF);
                    }
                }
                invalidate();
                boolean active = !success && scanning;
                if (active || need || wt <= 420) postDelayed(this, 33);
                else animating = false;
            }
        };

        OverlayView(Context c) {
            super(c);
            dim.setColor(0x9E060B14);
            border.setStyle(Paint.Style.STROKE);
            border.setStrokeWidth(Ui.dp(c, 1.4f));
            border.setColor(0x66FFFFFF);
            bracket.setStyle(Paint.Style.STROKE);
            bracket.setStrokeWidth(Ui.dp(c, 3.2f));
            bracket.setStrokeCap(Paint.Cap.ROUND);
            bracket.setColor(Ui.ACCENT);
            scanPaint.setStrokeWidth(Ui.dp(c, 2f));
            scanPaint.setColor(0xAA4C8DFF);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(Ui.dp(c, 2.2f));
            ringPaint.setColor(0xCCFFFFFF);
        }

        void setPreviewRect(int w, int h) {
            previewWpx = w;
            previewHpx = h;
            invalidate();
        }

        void setPreviewTop(int h) {
            invalidate();
        }

        void markSuccess() {
            success = true;
            successAt = SystemClock.uptimeMillis();
            bracket.setColor(0xFF34D399);
            border.setColor(0x9934D399);
            invalidate();
        }

        void pulseWarn() {
            warnAt = SystemClock.uptimeMillis();
            bracket.setColor(0xFFFBBF24);
            startAnim();
        }

        void focusRingAt(float x, float y) {
            focusX = x;
            focusY = y;
            focusAt = SystemClock.uptimeMillis();
            startAnim();
        }

        private void startAnim() {
            if (!animating && isAttachedToWindowCompat()) {
                animating = true;
                postDelayed(tick, 16);
            }
        }

        private boolean isAttachedToWindowCompat() {
            return getWindowToken() != null;
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            startAnim();
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(tick);
            animating = false;
            super.onDetachedFromWindow();
        }

        private void frameRect(int w, int h) {
            int side = Math.min((int) (w * 0.74f), (int) (h * 0.44f));
            int cx = w / 2;
            int cy = (int) (h * 0.43f);
            rect.set(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f);
            // 保证取景框落在预览画面内（有线电视/小屏不越界）
            if (previewWpx > 0 && previewHpx > 0) {
                float top = (h - previewHpx) / 2f, bottom = (h + previewHpx) / 2f;
                if (rect.top < top + Ui.dp(getContext(), 8)) {
                    rect.offset(0, top + Ui.dp(getContext(), 8) - rect.top);
                }
                if (rect.bottom > bottom - Ui.dp(getContext(), 8)) {
                    rect.offset(0, bottom - Ui.dp(getContext(), 8) - rect.bottom);
                }
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            frameRect(w, h);
            float l = rect.left, t = rect.top, r = rect.right, b = rect.bottom;
            long now = SystemClock.uptimeMillis();

            // 四周压暗，中间留透明取景框
            canvas.drawRect(0, 0, w, t, dim);
            canvas.drawRect(0, b, w, h, dim);
            canvas.drawRect(0, t, l, b, dim);
            canvas.drawRect(r, t, w, b, dim);

            float rad = Ui.dp(getContext(), 12);
            canvas.drawRoundRect(rect, rad, rad, border);

            // 非成功状态下在框内画一条上下往返的扫描光线
            if (!success && scanning) {
                float sy = t + Ui.dp(getContext(), 10) + (b - t - Ui.dp(getContext(), 20)) * scanPhase;
                canvas.save();
                android.graphics.Path clip = new android.graphics.Path();
                clip.addRoundRect(rect, rad, rad, android.graphics.Path.Direction.CW);
                canvas.clipPath(clip);
                canvas.drawLine(l + Ui.dp(getContext(), 6), sy, r - Ui.dp(getContext(), 6), sy, scanPaint);
                canvas.restore();
            }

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

            // 点击对焦环：由大变小并淡出
            if (focusX >= 0 && now - focusAt < 520) {
                float p = (now - focusAt) / 520f;
                float rr = Ui.dp(getContext(), 18 + 14 * p);
                ringPaint.setAlpha((int) (220 * (1f - p)));
                canvas.drawCircle(focusX, focusY, rr, ringPaint);
            }
        }
    }
}
