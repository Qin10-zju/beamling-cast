package com.beamling.app;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Beamling 接收端（投影仪/电视）v0.9.1：
 *  - TCP 8765：H.264/H.265 + AAC 硬解显示；单客户端闸门；PIN 投屏码（同 IP 60s 内错 5 次锁 30s）
 *  - 协议 v0.7：type6 心跳保活（静止画面不产帧也不误判断线）；codecId bit3 协商反馈，
 *              每 200ms 回 36 字节状态包（延迟/队列/needKey/ping 回显/错误码）
 *  - 流阶段阻塞读 + 独立看门狗（杜绝慢网络下 readFully 中途超时）；异常重建解码器
 *  - UDP 8766：单播探测应答（BEAMLING_DISCOVER → 立即回 BEAMLING|port|model|ver）+ 兼容旧广播
 *  - HTTP 8767：/version + /Beamling.apk 自更新
 *  - UI：舞台式等待页（品牌 + 4 位投屏码牌 + 双端指引）/ 投屏态自动淡出状态胶囊 / 遥控焦点高亮控制面板
 */
public class ReceiverActivity extends Activity {
    private static final String TAG = "BeamlingR";
    static final int PORT = 8765;
    static final int DISCOVERY_PORT = 8766;
    static final int MAGIC = 0x424C5354; // "BLST"
    static final int UPDATE_PORT = 8767;
    static final int FB_MAGIC = 0x5A;

    /** 当前实例，供待机唤醒时拉回前台（进程由 ReceiverService 前台服务保活） */
    private static volatile ReceiverActivity inst;

    /** 接收界面是否存活（ReceiverService 看门狗据此判断是否需要重新拉起接收端，v0.12.0） */
    static boolean isAlive() {
        return inst != null;
    }

    private SurfaceView surfaceView;
    private LinearLayout waitingPanel, topBar, ctrlPanel, waitError;
    /** 等待页容器：宽屏直接居中 waitingPanel，窄屏用 ScrollView 包住避免小屏溢出 */
    private View waitingContainer;
    private TextView waitErrorText, waitHint, statusTop, ctrlInfo;
    private TextView closeBtn, discBtn;
    private LinearLayout qrCard;
    private QrView qrView;
    private TextView qrUrl;
    private final TextView[] pinTiles = new TextView[4];
    private View pulseDotWait, pulseDotTop;
    private ObjectAnimator pulseAnim1, pulseAnim2;

    private int sessionPin = 0;
    private static final long SYNC_DROP_US = 150000L; // 视频落后音频 >150ms 就丢弃不渲染
    private static final long IDLE_TIMEOUT_MS = 6000L; // 完全收不到任何数据（含心跳）多久判对端失联

    // PIN 失败限速（按来源 IP）：60s 窗口内错 5 次锁 30s；成功后清零
    private static final int PIN_MAX_FAILS = 5;
    private static final long PIN_FAIL_WINDOW_MS = 60000L;
    private static final long PIN_LOCK_MS = 30000L;
    private static final int PIN_MAX_TRACKED_IPS = 64;
    private final Object pinGuard = new Object();
    private final HashMap<String, PinFail> pinFails = new HashMap<String, PinFail>();

    private static final class PinFail {
        int fails;
        long firstMs;
        long lockUntilMs;
    }

    private volatile Surface surface;
    private volatile boolean running = true;
    private volatile Socket clientSocket;
    private volatile boolean casting = false;
    private volatile boolean manualDisconnect = false;
    /** 握手（header）阶段标志：此阶段的对端断开/超时/非本协议流量都静默处理，不在等待页报错 */
    private volatile boolean headerStage = false;

    // 当前会话的画面信息（供控制面板展示）
    private volatile int liveW = 0, liveH = 0;
    private volatile boolean liveHasAudio = false, liveHd = false, liveHevc = false;

    private ServerSocket serverSocket;
    private DatagramSocket discoverySocket;
    private ServerSocket updateServer;
    private java.util.concurrent.ExecutorService httpPool;
    private volatile String apkSha = null;

    private static final int QUEUE_CAP_LATENCY = 2;
    private static final int QUEUE_CAP_HD = 6;
    private final AtomicBoolean sessionBusy = new AtomicBoolean(false);
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private final Runnable hideTopBar = new Runnable() {
        @Override
        public void run() {
            if (topBar.getVisibility() != View.VISIBLE) return;
            topBar.animate().alpha(0f).setDuration(320).withEndAction(new Runnable() {
                @Override
                public void run() {
                    topBar.setVisibility(View.GONE);
                    topBar.setAlpha(1f);
                }
            }).start();
        }
    };

    static final class Frame {
        final byte[] data;
        final boolean key;
        final long ptsUs;
        Frame(byte[] d, boolean k) { this(d, k, 0L); }
        Frame(byte[] d, boolean k, long p) { data = d; key = k; ptsUs = p; }
    }

    /** 握手未完成就结束（端口探测、取消连接等）：不显示错误 */
    private static final class SilentEnd extends Exception {
        private static final long serialVersionUID = 1L;
    }

    /** 有界视频帧队列：满时整段丢弃并进入 dropping，直到下一个关键帧才恢复（保证解码参考链完整） */
    static final class VQueue {
        private final int cap;
        private final java.util.ArrayDeque<Frame> dq = new java.util.ArrayDeque<Frame>();
        private boolean dropping = false;
        VQueue(int cap) { this.cap = cap; }
        synchronized void offer(Frame f) {
            if (f.key) { dq.clear(); dropping = false; }
            else if (dropping) return;
            if (dq.size() >= cap) { dq.clear(); dropping = true; return; }
            dq.add(f);
            notifyAll();
        }
        synchronized void requireKey() { dq.clear(); dropping = true; notifyAll(); }
        synchronized int depth() { return dq.size(); }
        synchronized Frame poll(long ms) throws InterruptedException {
            if (dq.isEmpty()) wait(ms);
            return dq.poll();
        }
        synchronized void clear() { dq.clear(); dropping = false; notifyAll(); }
    }

    /** 当前会话的视频参数（分辨率/csd）；旋转时由 type 5 更新，解码线程按版本号重建解码器 */
    static final class VideoCfg {
        int w, h, ver;
        byte[] csd0, csd1;
        VideoCfg(int w, int h, byte[] c0, byte[] c1) {
            this.w = w; this.h = h; this.csd0 = c0; this.csd1 = c1; this.ver = 1;
        }
        synchronized void update(int nw, int nh, byte[] c0, byte[] c1) {
            w = nw; h = nh; csd0 = c0; csd1 = c1; ver++;
        }
    }

    /** 判断一帧（Annex-B，可能含多个 NAL）是否为关键帧：H.264 = NAL 5；HEVC = 16..21 */
    private static boolean isKeyFrame(byte[] au, boolean hevc) {
        int n = au.length, i = 0;
        while (i + 3 < n) {
            if (au[i] == 0 && au[i + 1] == 0 && au[i + 2] == 1) {
                int p = i + 3;
                if (au[i + 3] == 0 && i + 4 < n && au[i + 4] == 1) p = i + 5;
                if (p >= n) break;
                int b = au[p] & 0xFF;
                if (!hevc) {
                    if ((b & 0x1F) == 5) return true;
                } else {
                    int t = (b & 0x7E) >> 1;
                    if (t >= 16 && t <= 21) return true;
                }
                i = p + 1;
            } else i++;
        }
        return false;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        retirePreviousInstance();
        inst = this;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        enterImmersive();
        // 待机/轻休眠时保活进程与 Wi-Fi，收到投屏后自动点亮屏幕
        ReceiverService.start(this);

        FrameLayout root = new FrameLayout(this);
        root.addView(new BackdropView(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        surfaceView = new SurfaceView(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        surfaceView.setVisibility(View.INVISIBLE); // 等待态不显示画面，也避免上一会话残帧留在 Surface

        buildWaitingUi(root);
        buildTopBar(root);
        buildCtrlPanel(root);

        surfaceView.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleCtrl(); }
        });

        setContentView(root);

        // 投屏码：首次生成 4 位，固定存 beamling_recv/pin
        SharedPreferences pinSp = getSharedPreferences("beamling_recv", MODE_PRIVATE);
        sessionPin = pinSp.getInt("pin", 0);
        if (sessionPin < 1000 || sessionPin > 9999) {
            sessionPin = 1000 + new java.util.Random().nextInt(9000);
            pinSp.edit().putInt("pin", sessionPin).apply();
        }
        String ps = String.valueOf(sessionPin);
        for (int i = 0; i < 4; i++) pinTiles[i].setText(i < ps.length() ? String.valueOf(ps.charAt(i)) : "");

        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) { surface = holder.getSurface(); }
            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                surface = holder.getSurface();
            }
            @Override
            public void surfaceDestroyed(SurfaceHolder holder) { surface = null; }
        });

        startPulse();
        showWaiting(null);
        ensureAppStandbyProp();

        new Thread(new Runnable() { @Override public void run() { acceptLoop(); } }, "accept").start();
        new Thread(new Runnable() { @Override public void run() { discoveryLoop(); } }, "discovery").start();
        new Thread(new Runnable() { @Override public void run() { runUpdateServer(); } }, "update-http").start();
    }

    @SuppressWarnings("deprecation")
    private void enterImmersive() {
        try {
            View decor = getWindow().getDecorView();
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        } catch (Exception ignore) { }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) enterImmersive();
    }

    private void startPulse() {
        pulseAnim1 = ObjectAnimator.ofFloat(pulseDotWait, "alpha", 1f, 0.22f);
        pulseAnim1.setDuration(900);
        pulseAnim1.setRepeatMode(ValueAnimator.REVERSE);
        pulseAnim1.setRepeatCount(ValueAnimator.INFINITE);
        pulseAnim1.start();
        pulseAnim2 = ObjectAnimator.ofFloat(pulseDotTop, "alpha", 1f, 0.22f);
        pulseAnim2.setDuration(900);
        pulseAnim2.setRepeatMode(ValueAnimator.REVERSE);
        pulseAnim2.setRepeatCount(ValueAnimator.INFINITE);
        pulseAnim2.start();
    }

    /** 进程内若已有旧实例（Activity 被重建 / 被重复启动），先让它停线程并释放端口，避免新实例 EADDRINUSE */
    private static void retirePreviousInstance() {
        ReceiverActivity old = inst;
        if (old == null) return;
        try {
            old.running = false;
            try { if (old.serverSocket != null) old.serverSocket.close(); } catch (Exception ignore) { }
            try { if (old.discoverySocket != null) old.discoverySocket.close(); } catch (Exception ignore) { }
            try { if (old.updateServer != null) old.updateServer.close(); } catch (Exception ignore) { }
            try { if (old.httpPool != null) old.httpPool.shutdownNow(); } catch (Exception ignore) { }
            old.serverSocket = null;
            old.discoverySocket = null;
            old.updateServer = null;
            Log.i(TAG, "retired previous instance");
        } catch (Exception ignore) { }
    }

    /** 绑定监听端口：被旧实例占用时重试几次（Activity 重建/旧实例尚未收尾） */
    private ServerSocket bindServer(int port, String what) throws Exception {
        java.net.BindException last = null;
        for (int attempt = 0; attempt < 8; attempt++) {
            ServerSocket ss = new ServerSocket();
            try {
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(port));
                if (attempt > 0) Log.i(TAG, what + " server bound after retry " + attempt);
                return ss;
            } catch (java.net.BindException be) {
                last = be;
                try { ss.close(); } catch (Exception ignore) { }
                try { Thread.sleep(400); } catch (InterruptedException ignore) { }
            }
        }
        throw last;
    }

    // ================= 等待页 UI =================
    private void buildWaitingUi(FrameLayout root) {
        boolean narrow = getResources().getDisplayMetrics().widthPixels < Ui.dp(this, 820);
        waitingPanel = new LinearLayout(this);
        waitingPanel.setOrientation(LinearLayout.VERTICAL);
        waitingPanel.setGravity(Gravity.CENTER_HORIZONTAL);
        int hp = Ui.dp(this, narrow ? 24 : 40);
        waitingPanel.setPadding(hp, Ui.dp(this, 16), hp, Ui.dp(this, 16));

        LinearLayout mainRow = new LinearLayout(this);
        mainRow.setOrientation(narrow ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        mainRow.setGravity(Gravity.CENTER);

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setGravity(Gravity.CENTER_HORIZONTAL);

        // 品牌行：渐变 Logo + Beamling
        LinearLayout brand = Ui.row(this);
        brand.setGravity(Gravity.CENTER);
        TextView logo = Ui.text(this, "B", 19, Color.WHITE, Ui.W_BOLD);
        logo.setGravity(Gravity.CENTER);
        logo.setLetterSpacing(0f);
        GradientDrawable lg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{Ui.ACCENT, Ui.ACCENT2});
        lg.setCornerRadius(Ui.dp(this, 11));
        logo.setBackground(lg);
        brand.addView(logo, new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36)));
        TextView brandName = Ui.text(this, "Beamling", 21, Ui.TEXT, Ui.W_BOLD);
        brandName.setLetterSpacing(0.02f);
        LinearLayout.LayoutParams bnlp = Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bnlp.leftMargin = Ui.dp(this, 10);
        brand.addView(brandName, bnlp);
        left.addView(brand);

        // 状态胶囊
        LinearLayout statusPill = Ui.row(this);
        statusPill.setGravity(Gravity.CENTER);
        statusPill.setBackground(Ui.roundStroke(this, 0xCC101725, 100, 1, Ui.STROKE));
        statusPill.setPadding(Ui.dp(this, 16), Ui.dp(this, 9), Ui.dp(this, 18), Ui.dp(this, 9));
        pulseDotWait = Ui.dot(this, Ui.ACCENT, 8);
        statusPill.addView(pulseDotWait);
        TextView st = Ui.text(this, "等待投屏连接", 14, 0xFF9DBBFF, Ui.W_MED);
        LinearLayout.LayoutParams stlp = Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stlp.leftMargin = Ui.dp(this, 9);
        statusPill.addView(st, stlp);
        LinearLayout.LayoutParams splp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        splp.topMargin = Ui.dp(this, 18);
        splp.gravity = Gravity.CENTER_HORIZONTAL;
        left.addView(statusPill, splp);

        // 投屏码标题
        TextView pinLabel = Ui.text(this, "投 屏 码", 13, Ui.SUB, Ui.W_MED);
        pinLabel.setLetterSpacing(0.28f);
        pinLabel.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams pllp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pllp.topMargin = Ui.dp(this, 22);
        pllp.gravity = Gravity.CENTER_HORIZONTAL;
        left.addView(pinLabel, pllp);

        // 四位大号投屏码牌
        LinearLayout pinRow = Ui.row(this);
        pinRow.setGravity(Gravity.CENTER);
        int tileW = narrow ? 60 : 74, tileH = narrow ? 76 : 90, tileGap = narrow ? 8 : 12;
        for (int i = 0; i < 4; i++) {
            TextView tile = Ui.text(this, "", narrow ? 38 : 44, Ui.TEXT, Ui.W_MONO_BOLD);
            tile.setGravity(Gravity.CENTER);
            tile.setIncludeFontPadding(false);
            GradientDrawable tg = Ui.gradientV(this, 0xFF1B2942, 0xFF121C2E, 18, 1.5f, 0xFF35507A);
            tile.setBackground(tg);
            tile.setElevation(Ui.dp(this, 2));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Ui.dp(this, tileW), Ui.dp(this, tileH));
            if (i > 0) lp.leftMargin = Ui.dp(this, tileGap);
            pinRow.addView(tile, lp);
            pinTiles[i] = tile;
        }
        LinearLayout.LayoutParams prlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        prlp.topMargin = Ui.dp(this, 12);
        left.addView(pinRow, prlp);

        TextView pinSub = Ui.text(this, "在手机或电脑上输入此码开始投屏", 13, Ui.SUB, Ui.W_REG);
        pinSub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams pslp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pslp.topMargin = Ui.dp(this, 12);
        pslp.gravity = Gravity.CENTER_HORIZONTAL;
        left.addView(pinSub, pslp);

        // 错误 / 中断提示胶囊
        waitError = new LinearLayout(this);
        waitError.setOrientation(LinearLayout.HORIZONTAL);
        waitError.setGravity(Gravity.CENTER_VERTICAL);
        waitError.setBackground(Ui.roundStroke(this, Ui.DANGER_BG, 100, 1.2f, Ui.DANGER_STROKE));
        waitError.setPadding(Ui.dp(this, 16), Ui.dp(this, 9), Ui.dp(this, 18), Ui.dp(this, 9));
        waitErrorText = Ui.text(this, "", 13, 0xFFFCA5A5, Ui.W_MED);
        waitError.addView(waitErrorText);
        waitError.setVisibility(View.GONE);
        LinearLayout.LayoutParams welp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        welp.topMargin = Ui.dp(this, 14);
        welp.gravity = Gravity.CENTER_HORIZONTAL;
        left.addView(waitError, welp);

        // ---- 扫码安装卡片：没装 App 的手机扫一扫即可安装 ----
        qrCard = new LinearLayout(this);
        qrCard.setOrientation(LinearLayout.VERTICAL);
        qrCard.setGravity(Gravity.CENTER_HORIZONTAL);
        GradientDrawable qbg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xF0162136, 0xF0101826});
        qbg.setCornerRadius(Ui.dp(this, 22));
        qbg.setStroke(Math.max(1, Ui.dp(this, 1)), 0xFF22324A);
        qrCard.setBackground(qbg);
        int qp = Ui.dp(this, 18);
        qrCard.setPadding(qp, qp, qp, qp);
        TextView qt = Ui.text(this, "扫码安装 / 投屏", 15.5f, Ui.TEXT, Ui.W_BOLD);
        qt.setGravity(Gravity.CENTER);
        qrCard.addView(qt);
        qrView = new QrView(this);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(Ui.dp(this, 220), Ui.dp(this, 220));
        qlp.topMargin = Ui.dp(this, 12);
        qrCard.addView(qrView, qlp);
        TextView qc = Ui.text(this, "没装 App？相机扫码下载安装\n已装 App？打开 App 扫码投屏", 12, Ui.SUB, Ui.W_REG);
        qc.setGravity(Gravity.CENTER);
        qrCard.addView(qc, Ui.mt(this, 12));
        qrUrl = Ui.text(this, "", 10.5f, Ui.MUTED, Ui.W_MONO);
        qrUrl.setGravity(Gravity.CENTER);
        qrCard.addView(qrUrl, Ui.mt(this, 6));

        if (narrow) {
            mainRow.addView(left, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            clp.topMargin = Ui.dp(this, 20);
            mainRow.addView(qrCard, clp);
        } else {
            // 左列固定宽度：内部投屏码牌按固定尺寸排布，避免 WRAP_CONTENT 父容器把两端挤压
            mainRow.addView(left, new LinearLayout.LayoutParams(
                    Ui.dp(this, 372), LinearLayout.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            clp.leftMargin = Ui.dp(this, 40);
            mainRow.addView(qrCard, clp);
        }
        waitingPanel.addView(mainRow);

        // 双端指引卡片（宽屏并排；窄屏纵向堆叠并撑满内容宽度，避免横向溢出）
        LinearLayout guideRow = new LinearLayout(this);
        guideRow.setOrientation(narrow ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        guideRow.setGravity(Gravity.CENTER);
        LinearLayout g1 = guideCard("手机投屏", "打开 Beamling → 选择本设备", "→ 输入屏幕上 4 位投屏码", Ui.ACCENT, Ui.ACCENT2);
        LinearLayout g2 = guideCard("电脑投屏", "运行 cast-gui.bat 控制台", "→ 选择本设备 → 输入投屏码", Ui.CYAN, Ui.ACCENT);
        if (narrow) {
            guideRow.addView(g1, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams gp2 = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            gp2.topMargin = Ui.dp(this, 12);
            guideRow.addView(g2, gp2);
        } else {
            LinearLayout.LayoutParams gp1 = new LinearLayout.LayoutParams(Ui.dp(this, 330), LinearLayout.LayoutParams.WRAP_CONTENT);
            guideRow.addView(g1, gp1);
            LinearLayout.LayoutParams gp2 = new LinearLayout.LayoutParams(Ui.dp(this, 330), LinearLayout.LayoutParams.WRAP_CONTENT);
            gp2.leftMargin = Ui.dp(this, 16);
            guideRow.addView(g2, gp2);
        }
        waitingPanel.addView(guideRow, Ui.mt(this, 22));

        // 脚注：机型 · IP · 端口 · 版本
        waitHint = Ui.text(this, "", 12, Ui.MUTED, Ui.W_REG);
        waitHint.setGravity(Gravity.CENTER);
        waitingPanel.addView(waitHint, Ui.mt(this, 16));

        if (narrow) {
            // 小屏（竖屏/小投影仪）等待页内容较高：放进 ScrollView，避免底部指引/脚注被裁掉
            android.widget.ScrollView sv = new android.widget.ScrollView(this);
            sv.setFillViewport(false);
            sv.setVerticalScrollBarEnabled(false);
            sv.setBackgroundColor(Color.TRANSPARENT);
            FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            waitingPanel.setPadding(hp, Ui.dp(this, 20), hp, Ui.dp(this, 24));
            sv.addView(waitingPanel, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            waitingContainer = sv;
            root.addView(sv, slp);
        } else {
            FrameLayout.LayoutParams wlp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            waitingContainer = waitingPanel;
            root.addView(waitingPanel, wlp);
        }
    }

    /** 刷新扫码安装二维码（IP 可能变化；无法生成时隐藏卡片） */
    private void refreshInstallQr() {
        try {
            String ip = localIp();
            if (ip == null || ip.startsWith("未知") || ip.length() < 7) {
                qrCard.setVisibility(View.GONE);
                return;
            }
            // 一码多用：浏览器/相机扫码打开即下载 APK（? 后参数被服务器忽略）；
            // App 内「扫码投屏」读取 pin 参数自动填入投屏码并连接
            String url = "http://" + ip + ":" + UPDATE_PORT + "/Beamling.apk?pin=" + sessionPin;
            QrCode q = QrCode.encode(url);
            if (q == null) {
                qrCard.setVisibility(View.GONE);
                return;
            }
            qrCard.setVisibility(View.VISIBLE);
            qrView.setQr(q);
            qrUrl.setText(ip + ":" + UPDATE_PORT + " · 投屏码已内置");
        } catch (Exception e) {
            Log.w(TAG, "qr refresh failed", e);
        }
    }

    private LinearLayout guideCard(String title, String line1, String line2, int c1, int c2) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xE6141D2E, 0xE6101725});
        bg.setCornerRadius(Ui.dp(this, 18));
        bg.setStroke(Math.max(1, Ui.dp(this, 1)), 0xFF1E2B3F);
        card.setBackground(bg);
        int p = Ui.dp(this, 16);
        card.setPadding(p, p, p, p);

        LinearLayout head = Ui.row(this);
        TextView icon = Ui.text(this, "▶", 11, Color.WHITE, Ui.W_BOLD);
        icon.setGravity(Gravity.CENTER);
        GradientDrawable ig = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{c1, c2});
        ig.setCornerRadius(Ui.dp(this, 9));
        icon.setBackground(ig);
        head.addView(icon, new LinearLayout.LayoutParams(Ui.dp(this, 28), Ui.dp(this, 28)));
        TextView t = Ui.text(this, title, 15, Ui.TEXT, Ui.W_MED);
        LinearLayout.LayoutParams tlp = Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = Ui.dp(this, 10);
        head.addView(t, tlp);
        card.addView(head);

        TextView l1 = Ui.text(this, line1, 12.5f, 0xFFB7C4D8, Ui.W_REG);
        card.addView(l1, Ui.mt(this, 10));
        TextView l2 = Ui.text(this, line2, 12.5f, Ui.SUB, Ui.W_REG);
        card.addView(l2, Ui.mt(this, 4));
        return card;
    }

    // ================= 投屏中状态胶囊 =================
    private void buildTopBar(FrameLayout root) {
        topBar = Ui.row(this);
        topBar.setBackground(Ui.roundStroke(this, 0xD90D1422, 100, 1, 0xFF25344B));
        topBar.setPadding(Ui.dp(this, 18), Ui.dp(this, 11), Ui.dp(this, 20), Ui.dp(this, 11));
        pulseDotTop = Ui.dot(this, Ui.OK, 8);
        topBar.addView(pulseDotTop);
        statusTop = Ui.text(this, "", 14, Ui.TEXT, Ui.W_MED);
        LinearLayout.LayoutParams slp = Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = Ui.dp(this, 10);
        topBar.addView(statusTop, slp);
        TextView hint = Ui.text(this, "按 OK 打开控制", 12, Ui.SUB, Ui.W_REG);
        LinearLayout.LayoutParams hlp = Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.leftMargin = Ui.dp(this, 18);
        topBar.addView(hint, hlp);
        topBar.setVisibility(View.GONE);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = Ui.dp(this, 24);
        root.addView(topBar, lp);
    }

    // ================= 控制面板 =================
    private void buildCtrlPanel(FrameLayout root) {
        ctrlPanel = new LinearLayout(this);
        ctrlPanel.setOrientation(LinearLayout.VERTICAL);
        ctrlPanel.setBackground(Ui.roundStroke(this, 0xF7101725, 22, 1, 0xFF2A3B55));
        int cp = Ui.dp(this, 24);
        ctrlPanel.setPadding(cp, cp, cp, cp);
        ctrlPanel.setVisibility(View.GONE);

        LinearLayout head = Ui.row(this);
        TextView title = Ui.text(this, "投屏控制", 15, Ui.TEXT, Ui.W_BOLD);
        head.addView(title, Ui.lpWeight(0, 1f));
        TextView tag = Ui.pill(this, "局域网直连", 11, 0xFF9DBBFF, Ui.ACCENT_TINT);
        head.addView(tag);
        ctrlPanel.addView(head);

        ctrlInfo = Ui.text(this, "", 13.5f, 0xFFB7C4D8, Ui.W_REG);
        ctrlPanel.addView(ctrlInfo, Ui.mt(this, 14));

        LinearLayout btnRow = Ui.row(this);
        closeBtn = Ui.text(this, "收起", 15, Ui.TEXT, Ui.W_MED);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setPadding(Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14));
        closeBtn.setBackground(Ui.focusable(
                Ui.roundStroke(this, Ui.CARD2, 14, 1, Ui.STROKE),
                Ui.roundStroke(this, 0xFF22345A, 14, 2, Ui.ACCENT)));
        closeBtn.setClickable(true);
        closeBtn.setFocusable(true);
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { hideCtrl(); }
        });

        discBtn = Ui.text(this, "断开本次投屏", 15, 0xFFFCA5A5, Ui.W_MED);
        discBtn.setGravity(Gravity.CENTER);
        discBtn.setPadding(Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14));
        discBtn.setBackground(Ui.focusable(
                Ui.roundStroke(this, 0xFF2A131B, 14, 1, Ui.DANGER_STROKE),
                Ui.roundStroke(this, Ui.DANGER_DEEP, 14, 2, 0xFFFFC9C9)));
        discBtn.setClickable(true);
        discBtn.setFocusable(true);
        discBtn.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean hasFocus) {
                discBtn.setTextColor(hasFocus ? Color.WHITE : 0xFFFCA5A5);
            }
        });
        discBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { disconnectClient(); }
        });

        LinearLayout.LayoutParams b1 = Ui.lpWeight(0, 1f);
        btnRow.addView(closeBtn, b1);
        LinearLayout.LayoutParams b2 = Ui.lpWeight(0, 1f);
        b2.leftMargin = Ui.dp(this, 12);
        btnRow.addView(discBtn, b2);
        ctrlPanel.addView(btnRow, Ui.mt(this, 18));

        TextView hint = Ui.text(this, "方向键移动 · OK 确认 · 返回键或点画面收起", 11.5f, Ui.MUTED, Ui.W_REG);
        hint.setGravity(Gravity.CENTER);
        ctrlPanel.addView(hint, Ui.mt(this, 14));

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                Ui.dp(this, 560), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        clp.bottomMargin = Ui.dp(this, 42);
        root.addView(ctrlPanel, clp);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_SPACE) {
            if (casting) {
                toggleCtrl();
                return true;
            }
        }
        if (keyCode == KeyEvent.KEYCODE_BACK && ctrlPanel.getVisibility() == View.VISIBLE) {
            hideCtrl();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public void onBackPressed() {
        // v0.12.0：返回键不再退出接收端（退出会关闭 8765/8766/8767 监听）。
        // 收起到后台继续待命：前台服务 + 看门狗保活，投屏到达仍会自动拉回前台。
        try { moveTaskToBack(true); } catch (Exception ignore) { }
    }

    private void toggleCtrl() {
        if (!casting) return;
        if (ctrlPanel.getVisibility() == View.VISIBLE) hideCtrl();
        else showCtrl();
    }

    private void showCtrl() {
        StringBuilder sb = new StringBuilder();
        sb.append("画面  ").append(liveW).append(" × ").append(liveH)
                .append("  ·  ").append(liveHevc ? "H.265" : "H.264").append("\n");
        sb.append("模式  ").append(liveHd ? "高清（6 帧抗抖缓冲）" : "低延迟（2 帧缓冲）").append("\n");
        sb.append("声音  ").append(liveHasAudio ? "开（系统内录 48kHz 立体声）" : "关");
        ctrlInfo.setText(sb.toString());
        ctrlPanel.setVisibility(View.VISIBLE);
        closeBtn.requestFocus();
    }

    private void hideCtrl() {
        ctrlPanel.setVisibility(View.GONE);
    }

    private void disconnectClient() {
        Socket cs = clientSocket;
        manualDisconnect = true;
        if (cs != null) {
            try { cs.close(); } catch (Exception ignore) { }
        }
        runOnUiThread(new Runnable() {
            @Override public void run() {
                ctrlPanel.setVisibility(View.GONE);
            }
        });
    }

    private String localIp() {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (nif.isLoopback() || !nif.isUp()) continue;
                String name = nif.getName();
                if (name == null || !name.startsWith("wlan")) continue;
                for (InetAddress a : Collections.list(nif.getInetAddresses())) {
                    if (!a.isLoopbackAddress() && a instanceof java.net.Inet4Address) {
                        return a.getHostAddress();
                    }
                }
            }
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (nif.isLoopback() || !nif.isUp()) continue;
                for (InetAddress a : Collections.list(nif.getInetAddresses())) {
                    if (!a.isLoopbackAddress() && a instanceof java.net.Inet4Address) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignore) { }
        return "未知 IP";
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    private String localInfoLine() {
        return Build.MODEL + " · " + localIp() + " · 端口 " + PORT + " · v" + versionName();
    }

    private void showWaiting(final String hint) {
        casting = false;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                surfaceView.setVisibility(View.INVISIBLE);
                uiHandler.removeCallbacks(hideTopBar);
                if (waitingContainer != null) waitingContainer.setVisibility(View.VISIBLE);
                waitingPanel.setVisibility(View.VISIBLE);
                topBar.animate().cancel();
                topBar.setAlpha(1f);
                topBar.setVisibility(View.GONE);
                ctrlPanel.setVisibility(View.GONE);
                waitHint.setText(localInfoLine());
                refreshInstallQr();
                if (hint == null || hint.isEmpty()) {
                    waitError.setVisibility(View.GONE);
                } else {
                    waitErrorText.setText(hint);
                    waitError.setVisibility(View.VISIBLE);
                }
            }
        });
    }

    private static String castingLine(int w, int h, boolean hasAudio, boolean hdMode, boolean hevc) {
        return "投屏中 · " + w + "×" + h + " · " + (hevc ? "H.265" : "H.264")
                + (hasAudio ? " · 带声音" : " · 静音")
                + (hdMode ? " · 高清" : " · 低延迟");
    }

    /** 按视频宽高比居中显示 SurfaceView（不拉伸） */
    private void applyVideoLayout(final int fw0, final int fh0, final CountDownLatch done) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    DisplayMetrics dmR = getResources().getDisplayMetrics();
                    float scale = Math.min(dmR.widthPixels / (float) fw0, dmR.heightPixels / (float) fh0);
                    int vw = Math.max(1, Math.round(fw0 * scale));
                    int vh = Math.max(1, Math.round(fh0 * scale));
                    ViewGroup.LayoutParams lp2 = surfaceView.getLayoutParams();
                    if (lp2 instanceof FrameLayout.LayoutParams) {
                        FrameLayout.LayoutParams f2 = (FrameLayout.LayoutParams) lp2;
                        f2.width = vw;
                        f2.height = vh;
                        f2.gravity = Gravity.CENTER;
                        surfaceView.setLayoutParams(f2);
                    }
                    surfaceView.setVisibility(View.VISIBLE);
                    surfaceView.bringToFront();
                    if (waitingContainer != null) waitingContainer.bringToFront();
                    topBar.bringToFront();
                    ctrlPanel.bringToFront();
                } finally {
                    if (done != null) done.countDown();
                }
            }
        });
    }

    private void showCasting(final int w, final int h, final boolean hasAudio,
                             final boolean hdMode, final boolean hevc) {
        casting = true;
        liveW = w; liveH = h; liveHasAudio = hasAudio; liveHd = hdMode; liveHevc = hevc;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (waitingContainer != null) waitingContainer.setVisibility(View.GONE);
                waitingPanel.setVisibility(View.GONE);
                ctrlPanel.setVisibility(View.GONE);
                statusTop.setText(castingLine(w, h, hasAudio, hdMode, hevc));
                topBar.animate().cancel();
                topBar.setAlpha(1f);
                topBar.setVisibility(View.VISIBLE);
                topBar.bringToFront();
                uiHandler.removeCallbacks(hideTopBar);
                uiHandler.postDelayed(hideTopBar, 3000);
            }
        });
    }

    // ---------- 自更新 HTTP 服务（8767）：/version + /Beamling.apk ----------
    private void runUpdateServer() {
        try {
            ServerSocket ss = bindServer(UPDATE_PORT, "update");
            updateServer = ss;
            Log.i(TAG, "update server on " + UPDATE_PORT);
            // v0.11.5：并发处理连接，避免一次 APK 下载/升级上传把 /key 遥控请求或 /show 堵在队列里
            httpPool = java.util.concurrent.Executors.newFixedThreadPool(6);
            while (running) {
                final Socket c = ss.accept();
                try {
                    httpPool.execute(new Runnable() {
                        @Override public void run() {
                            try { handleUpdateRequest(c); }
                            catch (Exception e) { Log.w(TAG, "update request error", e); }
                            finally { try { c.close(); } catch (Exception ignore) { } }
                        }
                    });
                } catch (Exception e) {
                    try { c.close(); } catch (Exception ignore) { }
                }
            }
        } catch (Exception e) {
            if (running) Log.w(TAG, "update server ended", e);
        }
    }

    private String apkShaCached(File apk) throws Exception {
        // 每次按当前文件重新计算（约 120KB，开销可忽略）：避免 APK 被系统升级替换后仍返回旧哈希
        String s = sha256Hex(apk);
        apkSha = s;
        return s;
    }

    private void handleUpdateRequest(Socket c) throws Exception {
        java.io.InputStream in = c.getInputStream();
        ByteArrayOutputStream lineBuf = new ByteArrayOutputStream();
        int b, n = 0;
        while (n < 1024 && (b = in.read()) >= 0) {
            n++;
            if (b == '\n') break;
            if (b != '\r') lineBuf.write(b);
        }
        String[] parts = new String(lineBuf.toByteArray(), "UTF-8").split(" ");
        String method = parts.length >= 1 ? parts[0] : "GET";
        String target = parts.length >= 2 ? parts[1] : "/";
        int q = target.indexOf('?');
        String query = q >= 0 ? target.substring(q + 1) : "";
        String path = q >= 0 ? target.substring(0, q) : target;

        // 读完请求头再响应，避免未读数据触发 TCP RST（同时解析 Content-Length / Expect）
        try { c.setSoTimeout(300); } catch (Exception ignore) { }
        int hcnt = 0, last = 0, last2 = 0;
        int contentLength = 0;
        boolean expectContinue = false;
        StringBuilder hline = new StringBuilder();
        try {
            while (hcnt < 16384) {
                int x = in.read();
                if (x < 0) break;
                hcnt++;
                if (x == '\n' && last == '\r' && last2 == '\n') break;
                if (x == '\n') {
                    String hl = hline.toString();
                    hline.setLength(0);
                    int colon = hl.indexOf(':');
                    if (colon > 0) {
                        String k = hl.substring(0, colon).trim();
                        String v = hl.substring(colon + 1).trim();
                        if (k.equalsIgnoreCase("Content-Length")) {
                            try { contentLength = Integer.parseInt(v); } catch (Exception ignore) { }
                        } else if (k.equalsIgnoreCase("Expect") && v.toLowerCase().contains("100-continue")) {
                            expectContinue = true;
                        }
                    }
                } else if (x != '\r') {
                    hline.append((char) x);
                }
                last2 = last;
                last = x;
            }
        } catch (Exception ignore) { }

        java.io.OutputStream out = c.getOutputStream();
        File apkFile = new File(getApplicationInfo().sourceDir);

        if ("POST".equalsIgnoreCase(method) && "/install".equals(path)) {
            // 手机端把本机 APK 推给投影仪升级：校验包名/版本/签名后调起系统安装器（需在投影仪上确认）
            String err = "";
            byte[] body = null;
            if (contentLength <= 0 || contentLength > 16 * 1024 * 1024) {
                err = "bad_length";
            } else {
                try {
                    if (expectContinue) {
                        out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes("UTF-8"));
                        out.flush();
                    }
                    c.setSoTimeout(30000);
                    body = new byte[contentLength];
                    int off = 0;
                    while (off < contentLength) {
                        int r = in.read(body, off, contentLength - off);
                        if (r < 0) break;
                        off += r;
                    }
                    if (off != contentLength) err = "incomplete";
                } catch (Exception e) {
                    err = "read_failed";
                }
            }
            String json = err.isEmpty() ? installPushedApk(body) : "{\"ok\":false,\"error\":\"" + err + "\"}";
            byte[] jb = json.getBytes("UTF-8");
            String head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n"
                    + "Content-Length: " + jb.length + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes("UTF-8"));
            out.write(jb);
            out.flush();
            return;
        }

        if ("/version".equals(path)) {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            String json = "{\"versionCode\":" + pi.versionCode
                    + ",\"versionName\":\"" + pi.versionName
                    + "\",\"size\":" + apkFile.length()
                    + ",\"sha256\":\"" + apkShaCached(apkFile) + "\"}";
            byte[] body = json.getBytes("UTF-8");
            String head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes("UTF-8"));
            out.write(body);
            out.flush();
        } else if ("/Beamling.apk".equals(path) || "/MiniCast.apk".equals(path)
                || "/beamling.apk".equals(path)) {
            // /MiniCast.apk：兼容更名前 MiniCast 旧版发送端（其更新器写死旧文件名），下载到 Beamling 安装包
            long size = apkFile.length();
            String head = "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.android.package-archive\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Content-Length: " + size + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes("UTF-8"));
            java.io.FileInputStream fis = new java.io.FileInputStream(apkFile);
            byte[] buf = new byte[65536];
            int r;
            while ((r = fis.read(buf)) > 0) out.write(buf, 0, r);
            fis.close();
            out.flush();
        } else if ("/key".equals(path)) {
            // 手机遥控模拟器：GET /key?code=<keyCode>&pin=<投屏码>[&repeat=1..20]
            // 通过 root 辅助进程（KeyDaemon）把按键注入投影仪；投屏码校验防止局域网任意人乱按。
            String pinParam = "", codeParam = "", repeatParam = "";
            for (String kv : query.split("&")) {
                int eq = kv.indexOf('=');
                if (eq <= 0) continue;
                String k = kv.substring(0, eq), v = kv.substring(eq + 1);
                try { v = java.net.URLDecoder.decode(v, "UTF-8"); } catch (Exception ignore) { }
                if ("pin".equals(k)) pinParam = v;
                else if ("code".equals(k)) codeParam = v;
                else if ("repeat".equals(k)) repeatParam = v;
            }
            boolean ok = false;
            String err = "";
            int code = -1, repeat = 1;
            try { code = Integer.parseInt(codeParam); } catch (Exception ignore) { }
            try { if (!repeatParam.isEmpty()) repeat = Integer.parseInt(repeatParam); } catch (Exception ignore) { }
            repeat = Math.max(1, Math.min(20, repeat));
            if (code <= 0 || code > 3000) {
                err = "bad_code";
            } else if (!String.valueOf(sessionPin).equals(pinParam)) {
                err = "bad_pin";
            } else {
                ok = injectRemoteKey(code, repeat);
                if (!ok) err = "no_key_inject";
                else Log.i(TAG, "remote key injected code=" + code + " x" + repeat);
            }
            byte[] body = ("{\"ok\":" + ok + (err.isEmpty() ? "" : ",\"error\":\"" + err + "\"") + "}").getBytes("UTF-8");
            String head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes("UTF-8"));
            out.write(body);
            out.flush();
        } else if ("/sleep".equals(path) || "/wake".equals(path)) {
            boolean isSleep = "/sleep".equals(path);
            boolean ok = true;
            String err = "";
            if (isSleep) {
                try {
                    boolean priv = checkCallingOrSelfPermission("android.permission.DEVICE_POWER") == android.content.pm.PackageManager.PERMISSION_GRANTED;
                    DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
                    ComponentName cn = new ComponentName(this, BeamlingAdminReceiver.class);
                    boolean admin = dpm != null && dpm.isAdminActive(cn);
                    if (priv || admin) {
                        // 先把 HTTP 响应发回去，再让系统休眠
                        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                            @Override public void run() { performSleep(); }
                        }, 180);
                    } else {
                        ok = false; err = "no_permission";
                    }
                } catch (Exception e) {
                    ok = false; err = "sleep_failed";
                    Log.w(TAG, "/sleep failed", e);
                }
            } else {
                ReceiverService.wakeTemporarily();
                bringToFront();
            }
            String json = "{\"ok\":" + ok + (err.isEmpty() ? "" : ",\"error\":\"" + err + "\"") + "}";
            byte[] body = json.getBytes("UTF-8");
            String head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n"
                    + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes("UTF-8"));
            out.write(body);
            out.flush();
        } else if ("/focus".equals(path)) {
            // 让投影仪重新自动对焦：拉起厂商对焦组件（com.threeto.autofocus/.MainActivity）
            boolean ok = true;
            String err = "";
            if (casting) {
                ok = false; err = "busy_casting";
            } else if (!hasFocusApp()) {
                ok = false; err = "no_focus_app";
            } else {
                ensureFocusBootProp();
                ReceiverService.wakeTemporarily();
                new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override public void run() { launchProjectorFocus(); }
                }, 300);
            }
            byte[] body = ("{\"ok\":" + ok + (err.isEmpty() ? "" : ",\"error\":\"" + err + "\"") + "}").getBytes("UTF-8");
            String head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n"
                    + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes("UTF-8"));
            out.write(body);
            out.flush();
        } else if ("/show".equals(path)) {
            // 手机遥控器「投屏界面」：校验投屏码后把后台的接收界面拉回前台（投屏会话不中断，Surface 重建后自动恢复画面）
            String pinParam = "";
            for (String kv : query.split("&")) {
                int eq = kv.indexOf('=');
                if (eq <= 0) continue;
                if ("pin".equals(kv.substring(0, eq))) {
                    try { pinParam = java.net.URLDecoder.decode(kv.substring(eq + 1), "UTF-8"); } catch (Exception ignore) { }
                }
            }
            boolean ok = true;
            String err = "";
            if (!String.valueOf(sessionPin).equals(pinParam)) {
                ok = false;
                err = "bad_pin";
            } else {
                try {
                    ReceiverService.wakeTemporarily();
                    bringToFront();
                    // 某些 ROM 会拦截后台应用的 startActivity（日志 Activity start request from uid stopped）：
                    // 再让本机 root 辅助进程用 am start 兜底把界面拉到前台（若辅助服务未运行则忽略）
                    requestLocalWake();
                } catch (Exception e) {
                    ok = false;
                    Log.w(TAG, "/show failed", e);
                }
            }
            byte[] body = ("{\"ok\":" + ok + (err.isEmpty() ? "" : ",\"error\":\"" + err + "\"") + "}").getBytes("UTF-8");
            String head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes("UTF-8"));
            out.write(body);
            out.flush();
        } else {
            byte[] body = "Not Found. Beamling HTTP server: GET /version /Beamling.apk /sleep /wake /focus /show /key; POST /install".getBytes("UTF-8");
            String head = "HTTP/1.1 404 Not Found\r\nContent-Type: text/plain; charset=utf-8\r\n"
                    + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes("UTF-8"));
            out.write(body);
            out.flush();
        }
    }

    /** 接收手机端推送的 APK：校验后写入 cache 并调起系统安装器（需在投影仪上确认安装） */
    private String installPushedApk(byte[] apk) {
        try {
            if (apk == null || apk.length < 1024) return "{\"ok\":false,\"error\":\"bad_apk\"}";
            File f = UpdateProvider.apkFile(this);
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(apk);
            fos.close();

            PackageManager pm = getPackageManager();
            PackageInfo arch = pm.getPackageArchiveInfo(f.getAbsolutePath(), 0);
            if (arch == null) return "{\"ok\":false,\"error\":\"bad_apk\"}";
            if (!getPackageName().equals(arch.packageName)) return "{\"ok\":false,\"error\":\"wrong_package\"}";
            int myVer = pm.getPackageInfo(getPackageName(), 0).versionCode;
            if (arch.versionCode <= myVer) {
                return "{\"ok\":false,\"error\":\"not_newer\",\"receiverVersionCode\":" + myVer
                        + ",\"pushedVersionCode\":" + arch.versionCode + "}";
            }
            // 签名一致性预检：不同签名无法覆盖安装，提前给出可读错误
            try {
                PackageInfo a2 = pm.getPackageArchiveInfo(f.getAbsolutePath(), PackageManager.GET_SIGNATURES);
                PackageInfo m2 = pm.getPackageInfo(getPackageName(), PackageManager.GET_SIGNATURES);
                if (a2 != null && a2.signatures != null && a2.signatures.length > 0
                        && m2.signatures != null && m2.signatures.length > 0
                        && !a2.signatures[0].toCharsString().equals(m2.signatures[0].toCharsString())) {
                    return "{\"ok\":false,\"error\":\"signature_mismatch\"}";
                }
            } catch (Throwable ignore) { }

            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        Uri apkUri = Uri.parse("content://" + UpdateProvider.AUTHORITY + "/update.apk");
                        Intent it = new Intent(Intent.ACTION_VIEW);
                        it.setDataAndType(apkUri, "application/vnd.android.package-archive");
                        it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(it);
                    } catch (Exception e) {
                        Log.w(TAG, "launch installer failed", e);
                    }
                }
            });
            Log.i(TAG, "pushed apk accepted, installer launched: v" + arch.versionCode);
            return "{\"ok\":true,\"mode\":\"prompt\",\"versionCode\":" + arch.versionCode + "}";
        } catch (Exception e) {
            Log.w(TAG, "install pushed apk failed", e);
            return "{\"ok\":false,\"error\":\"install_failed\"}";
        }
    }

    /** 进入系统休眠/待机：优先 PowerManager.goToSleep（需 DEVICE_POWER，特权系统版），否则退回设备管理 lockNow()。 */
    private boolean hasFocusApp() {
        try {
            return getPackageManager().getPackageInfo("com.threeto.autofocus", 0) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 遥控器电源键（HiTvService Util.gotoStandBy 读 setting_standby_mode=shutdown）走真关机，风扇停、断网；
     * 本 App 的 /sleep 走 goToSleep/lockNow → SCREEN_OFF，由 HiSuspend 读 persist.sys.suspend.mode=lightsleep
     * 进入轻休眠（保 Wi-Fi，可 /wake 与投屏自动唤醒）。
     * 真关机时厂商 HiRMBroadcastReceiver 会把持久属性 persist.sys.suspend.mode 改回 shutdown，
     * 因此接收端启动时把它恢复为 lightsleep；不改 setting_standby_mode，遥控器关机仍是真关机。
     */
    private static void ensureAppStandbyProp() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object cur = sp.getMethod("get", String.class).invoke(null, "persist.sys.suspend.mode");
            if ("lightsleep".equals(cur)) return;
            sp.getMethod("set", String.class, String.class).invoke(null, "persist.sys.suspend.mode", "lightsleep");
            Log.i(TAG, "restored persist.sys.suspend.mode=lightsleep (was " + cur + ")");
        } catch (Throwable t) {
            Log.w(TAG, "ensureAppStandbyProp via reflection failed: " + t);
        }
        try {
            Runtime.getRuntime().exec(new String[]{"/system/bin/setprop", "persist.sys.suspend.mode", "lightsleep"});
        } catch (Throwable ignore) { }
    }

    /** 厂商对焦组件要求系统属性 sys.threeto.bootcompleted=1 才真正执行（否则 onCreate 直接 finish） */
    private static void ensureFocusBootProp() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method set = sp.getMethod("set", String.class, String.class);
            set.invoke(null, "sys.threeto.bootcompleted", "1");
        } catch (Throwable t) {
            Log.w(TAG, "focus boot prop via reflection failed: " + t);
        }
        try {
            Runtime.getRuntime().exec(new String[]{"/system/bin/setprop", "sys.threeto.bootcompleted", "1"});
        } catch (Throwable ignore) { }
    }

    private void launchProjectorFocus() {
        try {
            Intent it = new Intent();
            it.setClassName("com.threeto.autofocus", "com.threeto.autofocus.MainActivity");
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
            Log.i(TAG, "/focus launched ThreetoAutoFocus");
        } catch (Exception e) {
            Log.w(TAG, "launch projector focus failed", e);
        }
    }

    // ================= 遥控按键注入（KeyDaemon） =================
    private static final int KEYD_PORT = 18768;
    private static volatile String keyTokenCache;

    private boolean sendKeyDaemon(int code, int repeat) {
        java.net.Socket ks = null;
        try {
            ks = new java.net.Socket();
            ks.connect(new java.net.InetSocketAddress("127.0.0.1", KEYD_PORT), 180);
            ks.setSoTimeout(700);
            String tok = keyDaemonToken();
            if (tok == null) return false;
            java.io.OutputStream os = ks.getOutputStream();
            os.write((tok + "," + code + "," + repeat + "\n").getBytes("UTF-8"));
            os.flush();
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(ks.getInputStream(), "UTF-8"));
            String resp = br.readLine();
            return "ok".equals(resp);
        } catch (Exception e) {
            return false;
        } finally {
            if (ks != null) try { ks.close(); } catch (Exception ignore) { }
        }
    }

    private static String keyDaemonToken() {
        String t = keyTokenCache;
        if (t != null) return t;
        java.io.FileInputStream fis = null;
        try {
            java.io.File f = new java.io.File("/data/misc/beamling_key_token");
            if (!f.exists() || f.length() <= 0 || f.length() > 256) return null;
            fis = new java.io.FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int off = 0, r;
            while (off < b.length && (r = fis.read(b, off, b.length - off)) > 0) off += r;
            t = new String(b, 0, off, "UTF-8").trim();
            if (t.isEmpty()) return null;
            keyTokenCache = t;
            return t;
        } catch (Throwable e) {
            return null;
        } finally {
            if (fis != null) try { fis.close(); } catch (Throwable ignore) { }
        }
    }

    private boolean isKeyDaemonAlive() {
        java.net.Socket ks = null;
        try {
            ks = new java.net.Socket();
            ks.connect(new java.net.InetSocketAddress("127.0.0.1", KEYD_PORT), 180);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (ks != null) try { ks.close(); } catch (Exception ignore) { }
        }
    }

    private void ensureKeyDaemon() {
        if (!isKeyDaemonAlive()) Log.w(TAG, "key daemon not running (init service beamling_keyd?)");
    }

    private boolean launchVendorActivity(String pkg, String cls) {
        try {
            Intent it = new Intent();
            it.setClassName(pkg, cls);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "launch " + pkg + "/" + cls + " failed: " + t);
            return false;
        }
    }

    /**
     * v0.11.5：音量+/-/静音直接调用 AudioManager 调整 STREAM_MUSIC（与实体键最终改的是同一系统音量），
     * 省掉「注入按键 → 厂商音量面板动画 → WAIT_FOR_FINISH 阻塞」约 200ms 的延迟；只在确认无变化时回退注入。
     * v0.11.6：必须带 FLAG_SHOW_UI —— 与实体遥控器一样弹出系统音量条（v0.11.5 传 flags=0，音量变了但屏幕无反馈）；
     * 已在最大/最小音量时也照常调用（系统仍显示音量条），与实体键观感一致。
     */
    private boolean directAudioKey(int code) {
        if (code != 24 && code != 25 && code != 164) return false;
        final int showUi = android.media.AudioManager.FLAG_SHOW_UI;
        try {
            android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return false;
            int stream = android.media.AudioManager.STREAM_MUSIC;
            int before = am.getStreamVolume(stream);
            int max = am.getStreamMaxVolume(stream);
            if (code == 24) {
                boolean atMax = before >= max;
                am.adjustStreamVolume(stream, android.media.AudioManager.ADJUST_RAISE, showUi);
                int after = am.getStreamVolume(stream);
                if (after != before) {
                    Log.i(TAG, "remote audio direct VOL+ " + before + "->" + after);
                    return true;
                }
                return atMax; // 已在最大音量：音量不变，音量条已由 FLAG_SHOW_UI 弹出
            }
            if (code == 25) {
                boolean atMin = before <= 0;
                am.adjustStreamVolume(stream, android.media.AudioManager.ADJUST_LOWER, showUi);
                int after = am.getStreamVolume(stream);
                if (after != before) {
                    Log.i(TAG, "remote audio direct VOL- " + before + "->" + after);
                    return true;
                }
                return atMin; // 已在最小音量：音量不变，音量条已由 FLAG_SHOW_UI 弹出
            }
            boolean muteBefore = am.isStreamMute(stream);
            am.adjustStreamVolume(stream, android.media.AudioManager.ADJUST_TOGGLE_MUTE, showUi);
            boolean muteAfter = am.isStreamMute(stream);
            if (muteAfter != muteBefore) {
                Log.i(TAG, "remote audio direct MUTE " + muteBefore + "->" + muteAfter);
                return true;
            }
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "direct audio adjust failed: " + t);
            return false;
        }
    }

    /** 返回 true 表示按键已交给辅助进程/系统处理 */
    private boolean injectRemoteKey(int code, int repeat) {
        if (directAudioKey(code)) return true;
        // 厂商特殊键：信号源列表 / 系统设置（直接拉起厂商页面，比注入标准 keycode 可靠）
        if (code == 178) {
            if (launchVendorActivity("com.hisilicon.tvsetting", "com.hisilicon.tvsetting.main.QuickSourceActivity")) return true;
        } else if (code == 2005) {
            if (launchVendorActivity("com.android.tv.settings", "com.android.tv.settings.MainSettings")) return true;
        }
        if (sendKeyDaemon(code, repeat)) return true;
        // 无 daemon 时的基础降级（无需 root 的按键）
        try {
            android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null && (code == 24 || code == 25 || code == 164)) {
                int dir = code == 24 ? android.media.AudioManager.ADJUST_RAISE
                        : code == 25 ? android.media.AudioManager.ADJUST_LOWER
                        : android.media.AudioManager.ADJUST_TOGGLE_MUTE;
                am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, dir,
                        android.media.AudioManager.FLAG_SHOW_UI);
                return true;
            }
            if (code == 3) {
                Intent home = new Intent(Intent.ACTION_MAIN);
                home.addCategory(Intent.CATEGORY_HOME);
                home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(home);
                return true;
            }
        } catch (Throwable ignore) { }
        return false;
    }

    private void performSleep() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            java.lang.reflect.Method m = android.os.PowerManager.class.getMethod("goToSleep", long.class);
            m.invoke(pm, android.os.SystemClock.uptimeMillis());
            Log.i(TAG, "goToSleep invoked");
            return;
        } catch (Throwable t) {
            Log.w(TAG, "goToSleep failed: " + t);
        }
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
            ComponentName cn = new ComponentName(this, BeamlingAdminReceiver.class);
            if (dpm != null && dpm.isAdminActive(cn)) {
                dpm.lockNow();
                Log.i(TAG, "lockNow invoked");
            }
        } catch (Throwable t) {
            Log.w(TAG, "lockNow failed: " + t);
        }
    }

    private static String sha256Hex(File f) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        java.io.FileInputStream fis = new java.io.FileInputStream(f);
        byte[] buf = new byte[65536];
        int r;
        while ((r = fis.read(buf)) > 0) md.update(buf, 0, r);
        fis.close();
        byte[] d = md.digest();
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte x : d) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    // ---------- UDP 8766：探测应答 + 兼容旧版广播 ----------
    private void discoveryLoop() {
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket(null);
            ds.setReuseAddress(true);
            try {
                ds.bind(new InetSocketAddress(DISCOVERY_PORT));
            } catch (Exception be) {
                // 绑定失败也不能失去广播能力：退回临时端口只发广播（收不到探测）
                try { ds.close(); } catch (Exception ignore) { }
                ds = new DatagramSocket();
                Log.w(TAG, "discovery bind fail, broadcast only", be);
            }
            ds.setBroadcast(true);
            ds.setSoTimeout(300);
            discoverySocket = ds;
            String model = Build.MODEL == null ? "Android" : Build.MODEL;
            String ver = versionName();
            byte[] adata = ("BEAMLING|" + PORT + "|" + model).getBytes("UTF-8");
            long nextAnnounce = 0;
            while (running) {
                long now = System.currentTimeMillis();
                if (now >= nextAnnounce) {
                    try {
                        ds.send(new DatagramPacket(adata, adata.length,
                                InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT));
                    } catch (Exception ignore) { }
                    nextAnnounce = now + 1200;
                }
                DatagramPacket p = new DatagramPacket(new byte[256], 256);
                try {
                    ds.receive(p);
                } catch (SocketTimeoutException te) {
                    continue;
                } catch (Exception re) {
                    if (!running) break;
                    continue;
                }
                String msg = new String(p.getData(), 0, p.getLength(), "UTF-8");
                if (msg.startsWith("BEAMLING_DISCOVER")) {
                    byte[] rep = ("BEAMLING|" + PORT + "|" + model + "|" + ver).getBytes("UTF-8");
                    try {
                        ds.send(new DatagramPacket(rep, rep.length, p.getAddress(), p.getPort()));
                    } catch (Exception ignore) { }
                }
            }
        } catch (Exception e) {
            if (running) Log.w(TAG, "discovery ended", e);
        }
    }

    // ---------- 反馈包：36 字节 ----------
    private static byte[] buildFeedback(int flags, int qdepth, int errCode, int videoAgeMs,
                                        long pingEcho, long lastVideoPts, int sessionMs) {
        byte[] b = new byte[36];
        b[0] = (byte) FB_MAGIC;
        b[1] = (byte) (flags & 0xFF);
        putInt(b, 4, qdepth);
        putInt(b, 8, errCode);
        putInt(b, 12, videoAgeMs);
        putLong(b, 16, pingEcho);
        putLong(b, 24, lastVideoPts);
        putInt(b, 32, sessionMs);
        return b;
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void putLong(byte[] b, int off, long v) {
        putInt(b, off, (int) (v >>> 32));
        putInt(b, off + 4, (int) v);
    }

    /** 头部校验失败时，若发送端支持反馈则先回错误包（errCode: 1=PIN错 2=旧协议 4=PIN尝试过多锁定）再断开 */
    private static void sendReject(Socket s, int errCode) {
        try {
            byte[] pkt = buildFeedback(2, 0, errCode, -1, 0L, 0L, 0);
            java.io.OutputStream o = s.getOutputStream();
            o.write(pkt);
            o.flush();
        } catch (Exception ignore) { }
    }

    /** 待机被唤醒时把本 Activity 重新拉到前台（幂等：已在前台时无副作用）。 */
    /** 通过本机 root 辅助进程（127.0.0.1:8768）am start 兜底：绕过 ROM 对后台应用 startActivity 的拦截 */
    private void requestLocalWake() {
        java.net.Socket s = null;
        try {
            s = new java.net.Socket();
            s.connect(new java.net.InetSocketAddress("127.0.0.1", 8768), 250);
            s.setSoTimeout(3500);
            java.io.OutputStream os = s.getOutputStream();
            os.write(("LAUNCH pin=" + sessionPin + "\n").getBytes("UTF-8"));
            os.flush();
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(), "UTF-8"));
            String r = br.readLine();
            Log.i(TAG, "/show local wake: " + r);
        } catch (Throwable ignore) {
        } finally {
            if (s != null) try { s.close(); } catch (Throwable ignore) { }
        }
    }

    private static void bringToFront() {
        ReceiverActivity a = inst;
        if (a == null) return;
        try {
            Intent it = new Intent(a, ReceiverActivity.class);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            a.startActivity(it);
        } catch (Exception e) {
            Log.w(TAG, "bringToFront failed", e);
        }
    }

    // ---------- TCP 接收 ----------
    private void acceptLoop() {
        try {
            serverSocket = bindServer(PORT, "cast");
            showWaiting(null);
            while (running) {
                final Socket s = serverSocket.accept();
                try { s.setTcpNoDelay(true); } catch (Exception ignore) { }
                if (!sessionBusy.compareAndSet(false, true)) {
                    Log.i(TAG, "busy casting, reject connection from " + s.getRemoteSocketAddress());
                    try { s.close(); } catch (Exception ignore) { }
                    continue;
                }
                // 有新连接：点亮屏幕并把接收界面拉回前台（待机/轻休眠下也能自动亮起）
                ReceiverService.wakeForCast();
                bringToFront();
                clientSocket = s;
                manualDisconnect = false;
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        String err = null;
                        try {
                            err = handleClient(s);
                        } catch (Exception e) {
                            if (e instanceof SilentEnd
                                    || (headerStage && (e instanceof EOFException
                                        || e instanceof SocketTimeoutException))) {
                                Log.i(TAG, "client left before handshake");
                                err = null;
                            } else {
                                Log.w(TAG, "client error", e);
                                err = e.getMessage();
                                if (err == null || err.isEmpty()) err = e.toString();
                            }
                        } finally {
                            headerStage = false;
                            clientSocket = null;
                            try { s.close(); } catch (Exception ignore) { }
                            ReceiverService.releaseCastWake();
                            showWaiting(err);
                            sessionBusy.set(false);
                        }
                    }
                }, "session").start();
            }
        } catch (Exception e) {
            if (running) {
                Log.e(TAG, "acceptLoop failed", e);
                showWaiting("启动失败：" + e);
            }
        }
    }

    private static byte[] readN(DataInputStream dis, int len) throws Exception {
        byte[] b = new byte[len];
        dis.readFully(b);
        return b;
    }

    /** 返回该 IP 剩余锁定毫秒数（0=未锁定）；顺带清理过期记录 */
    private long pinLockRemainingMs(String ip, long now) {
        synchronized (pinGuard) {
            PinFail f = pinFails.get(ip);
            if (f == null) return 0L;
            if (f.lockUntilMs > now) return f.lockUntilMs - now;
            if (f.lockUntilMs != 0L) { // 锁定已过期，重新计数
                pinFails.remove(ip);
                return 0L;
            }
            if (now - f.firstMs > PIN_FAIL_WINDOW_MS) pinFails.remove(ip);
            return 0L;
        }
    }

    /** 记一次 PIN 失败；若因此触发锁定，返回锁定毫秒数（否则 0） */
    private long notePinFailure(String ip, long now) {
        synchronized (pinGuard) {
            PinFail f = pinFails.get(ip);
            if (f == null) {
                if (pinFails.size() >= PIN_MAX_TRACKED_IPS) prunePinFails(now);
                f = new PinFail();
                f.firstMs = now;
                pinFails.put(ip, f);
            } else if (now - f.firstMs > PIN_FAIL_WINDOW_MS) {
                f.fails = 0;
                f.firstMs = now;
                f.lockUntilMs = 0L;
            }
            f.fails++;
            if (f.fails >= PIN_MAX_FAILS) {
                f.fails = 0;
                f.firstMs = now;
                f.lockUntilMs = now + PIN_LOCK_MS;
                return PIN_LOCK_MS;
            }
            return 0L;
        }
    }

    private void notePinSuccess(String ip) {
        synchronized (pinGuard) { pinFails.remove(ip); }
    }

    private void prunePinFails(long now) {
        Iterator<Map.Entry<String, PinFail>> it = pinFails.entrySet().iterator();
        while (it.hasNext()) {
            PinFail f = it.next().getValue();
            if ((f.lockUntilMs != 0L && f.lockUntilMs <= now)
                    || (f.lockUntilMs == 0L && now - f.firstMs > PIN_FAIL_WINDOW_MS)) {
                it.remove();
            }
        }
        if (pinFails.size() >= PIN_MAX_TRACKED_IPS) pinFails.clear();
    }

    private String handleClient(final Socket s) throws Exception {
        s.setSoTimeout(10000); // 仅 header 阶段：10 秒内必须发来 header
        headerStage = true;
        DataInputStream dis = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 20));

        int magic = dis.readInt();
        if (magic != MAGIC) {
            throw new SilentEnd(); // 非 Beamling 协议流量（端口探测/扫描）：静默忽略
        }
        int w = dis.readInt();
        int h = dis.readInt();
        int codecId = dis.readInt();
        byte[] csd0 = readN(dis, dis.readInt());
        byte[] csd1 = readN(dis, dis.readInt());
        int audioPresent = dis.readInt();
        int sampleRate = 0, channels = 0;
        if (audioPresent == 1) {
            sampleRate = dis.readInt();
            channels = dis.readInt();
        }
        // codecId 位：bit0=HEVC，bit1=高清模式，bit2=带投屏码，bit3=支持反馈
        final boolean isHevc = (codecId & 1) != 0;
        final boolean hdMode = (codecId & 2) != 0;
        final boolean fbEnabled = (codecId & 8) != 0;
        boolean hasPinField = (codecId & 4) != 0;
        int gotPin = -1;
        if (hasPinField) gotPin = dis.readInt();
        if (!hasPinField) {
            sendReject(s, 2);
            throw new IllegalStateException("需要新版客户端（带投屏码）");
        }
        String peerIp = s.getInetAddress() != null ? s.getInetAddress().getHostAddress() : "?";
        long nowMs = System.currentTimeMillis();
        long lockRem = pinLockRemainingMs(peerIp, nowMs);
        if (lockRem > 0) {
            int sec = (int) ((lockRem + 999L) / 1000L);
            sendReject(s, 4);
            Log.w(TAG, "pin locked ip=" + peerIp + " remain=" + sec + "s");
            throw new IllegalStateException("投屏码尝试次数过多，请 " + sec + " 秒后再试");
        }
        if (gotPin != sessionPin) {
            long locked = notePinFailure(peerIp, nowMs);
            if (locked > 0) {
                sendReject(s, 4);
                Log.w(TAG, "pin locked after " + PIN_MAX_FAILS + " failures ip=" + peerIp);
                throw new IllegalStateException("投屏码尝试次数过多，请 " + (PIN_LOCK_MS / 1000) + " 秒后再试");
            }
            sendReject(s, 1);
            throw new IllegalStateException("投屏码错误");
        }
        notePinSuccess(peerIp);

        // 流阶段：阻塞读 + 独立看门狗（杜绝慢网络 readFully 中途超时造成无声掉线）
        headerStage = false;
        s.setSoTimeout(0);

        final VQueue vq = new VQueue(hdMode ? QUEUE_CAP_HD : QUEUE_CAP_LATENCY);
        final LinkedBlockingQueue<Frame> aq = new LinkedBlockingQueue<Frame>(16);
        final AtomicLong lastAudioPtsUs = new AtomicLong(0L);
        final AtomicBoolean alive = new AtomicBoolean(true);
        final AtomicReference<String> endReason = new AtomicReference<String>(null);
        final VideoCfg cfg = new VideoCfg(w, h, csd0, csd1);
        final long sessionStart = System.currentTimeMillis();
        final long[] lastAny = {sessionStart};

        // 反馈所需状态（供 reader / vdec / 反馈线程共享）
        final AtomicLong lastVideoArriveMs = new AtomicLong(-1L);
        final AtomicLong lastVideoPts = new AtomicLong(0L);
        final AtomicLong lastPingEcho = new AtomicLong(0L);
        final AtomicBoolean needKey = new AtomicBoolean(true);
        final Object sockWriteLock = new Object();
        final DataOutputStream fbOut;
        try {
            fbOut = fbEnabled ? new DataOutputStream(s.getOutputStream()) : null;
        } catch (Exception e) {
            throw new IOException("open feedback stream failed: " + e);
        }

        Log.i(TAG, "client connected " + w + "x" + h + " audio=" + audioPresent
                + " mode=" + (hdMode ? "hd(q=" + QUEUE_CAP_HD + ")" : "latency(q=" + QUEUE_CAP_LATENCY + ")")
                + " hevc=" + isHevc + " feedback=" + fbEnabled);

        final CountDownLatch layoutDone = new CountDownLatch(1);
        applyVideoLayout(w, h, layoutDone);
        try { layoutDone.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignore) { }

        showCasting(w, h, audioPresent == 1, hdMode, isHevc);

        // ---- 读线程：持续排空 socket（阻塞读）+ 分发 ----
        final DataInputStream in = dis;
        final boolean hasAudio = (audioPresent == 1);
        Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    while (running && alive.get()) {
                        int type = in.readUnsignedByte();
                        int len = in.readInt();
                        if (len <= 0 || len > 8 * 1024 * 1024) throw new IOException("bad frame len " + len);
                        long pts = (type == 3 || type == 4) ? in.readLong() : 0L;
                        byte[] d = new byte[len];
                        in.readFully(d);
                        lastAny[0] = System.currentTimeMillis();
                        if (type == 0 || type == 3) {
                            if (type == 3) lastVideoPts.set(pts);
                            lastVideoArriveMs.set(System.currentTimeMillis());
                            boolean key = isKeyFrame(d, isHevc);
                            if (key) needKey.set(false);
                            vq.offer(new Frame(d, key, pts));
                        } else if ((type == 1 || type == 4) && hasAudio) {
                            if (type == 4) lastAudioPtsUs.set(pts);
                            offerDrop(aq, new Frame(d, false, pts));
                        } else if (type == 2) {
                            Log.i(TAG, "peer: " + new String(d, "UTF-8"));
                        } else if (type == 5) {
                            try {
                                DataInputStream bis = new DataInputStream(new ByteArrayInputStream(d));
                                final int nw = bis.readInt();
                                final int nh = bis.readInt();
                                int l0 = bis.readInt();
                                if (l0 < 0 || l0 > 4096) throw new IllegalArgumentException("csd0 len " + l0);
                                byte[] c0 = new byte[l0];
                                bis.readFully(c0);
                                int l1 = bis.readInt();
                                if (l1 < 0 || l1 > 4096) throw new IllegalArgumentException("csd1 len " + l1);
                                byte[] c1 = new byte[l1];
                                bis.readFully(c1);
                                if (nw <= 0 || nh <= 0 || nw > 4096 || nh > 4096) {
                                    throw new IllegalArgumentException("size " + nw + "x" + nh);
                                }
                                cfg.update(nw, nh, c0, c1);
                                needKey.set(true);
                                applyVideoLayout(nw, nh, null);
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        liveW = nw;
                                        liveH = nh;
                                        statusTop.setText(castingLine(nw, nh, hasAudio, hdMode, isHevc));
                                    }
                                });
                                Log.i(TAG, "video reconfig " + nw + "x" + nh + " csd=" + l0 + "/" + l1);
                            } catch (Exception e) {
                                Log.w(TAG, "bad reconfig frame", e);
                            }
                        } else if (type == 6) {
                            // 心跳：刷新活跃时间（lastAny 已更新）；若支持反馈则立刻回一包带 ping 回显 → 发送端可精确算 RTT
                            if (d.length >= 8) {
                                long v = 0;
                                for (int i = 0; i < 8; i++) v = (v << 8) | (d[i] & 0xFFL);
                                lastPingEcho.set(v);
                                if (fbEnabled && fbOut != null) {
                                    try {
                                        int flags = (hasAudio ? 1 : 0) | (needKey.get() ? 4 : 0) | (hdMode ? 8 : 0);
                                        long lva = lastVideoArriveMs.get();
                                        int age = lva < 0 ? -1 : (int) Math.max(0, Math.min(1500, System.currentTimeMillis() - lva));
                                        int sess = (int) Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - sessionStart);
                                        byte[] pkt = buildFeedback(flags, vq.depth(), 0, age, v, lastVideoPts.get(), sess);
                                        synchronized (sockWriteLock) {
                                            fbOut.write(pkt);
                                            fbOut.flush();
                                        }
                                    } catch (Exception ignore) { }
                                }
                            }
                        }
                    }
                } catch (EOFException eof) {
                    // 对端正常关闭
                } catch (java.net.SocketException se) {
                    if (alive.get()) {
                        endReason.compareAndSet(null, "连接已中断");
                        Log.w(TAG, "reader socket ended", se);
                    }
                } catch (Exception e) {
                    if (alive.get()) {
                        endReason.compareAndSet(null, "连接异常中断");
                        Log.w(TAG, "reader ended", e);
                    }
                } finally {
                    alive.set(false);
                }
            }
        }, "reader");

        // ---- 看门狗：只按“完全无数据（含心跳）”判失联 ----
        final Thread watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    while (running && alive.get()) {
                        Thread.sleep(400);
                        if (System.currentTimeMillis() - lastAny[0] > IDLE_TIMEOUT_MS) {
                            endReason.compareAndSet(null, "投屏已中断（超时未收到数据）");
                            alive.set(false);
                            Log.w(TAG, "client idle >" + IDLE_TIMEOUT_MS + "ms, disconnect");
                            try { s.close(); } catch (Exception ignore) { }
                            break;
                        }
                    }
                } catch (InterruptedException ignore) { }
            }
        }, "watchdog");

        // ---- 音频解码器 ----
        final MediaCodec adec;
        final AudioTrack track;
        if (hasAudio) {
            MediaFormat afmt = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, channels);
            afmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            afmt.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(audioSpecificConfig(sampleRate, channels)));
            adec = MediaCodec.createDecoderByType("audio/mp4a-latm");
            adec.configure(afmt, null, null, 0);
            adec.start();

            AudioFormat.Builder afb = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO);
            int minTrackBuf = AudioTrack.getMinBufferSize(sampleRate,
                    channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (minTrackBuf <= 0) minTrackBuf = 48000 * 4;
            track = new AudioTrack.Builder()
                    .setAudioFormat(afb.build())
                    .setBufferSizeInBytes(Math.max(minTrackBuf * 2, 8192))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track.play();
        } else {
            adec = null;
            track = null;
        }

        // ---- 反馈线程：每 200ms 回 36 字节状态包 ----
        Thread fbThread = null;
        if (fbEnabled) {
            fbThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        while (running && alive.get()) {
                            int flags = (hasAudio ? 1 : 0) | (needKey.get() ? 4 : 0) | (hdMode ? 8 : 0);
                            long lva = lastVideoArriveMs.get();
                            int age = lva < 0 ? -1 : (int) Math.max(0, Math.min(1500, System.currentTimeMillis() - lva));
                            int sess = (int) Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - sessionStart);
                            // 周期包不回显 ping（只有收到心跳时的即时回包才带 pingEcho），避免发送端把
                            // “上次心跳到本次周期包”的等待时间误当成 RTT
                            byte[] pkt = buildFeedback(flags, vq.depth(), 0, age,
                                    0L, lastVideoPts.get(), sess);
                            synchronized (sockWriteLock) {
                                fbOut.write(pkt);
                                fbOut.flush();
                            }
                            try { Thread.sleep(200); } catch (InterruptedException ie) { break; }
                        }
                    } catch (Exception ignore) { }
                }
            }, "feedback");
            fbThread.setDaemon(true);
        }

        // ---- 视频解码线程：自带重建 + 关键帧重同步 + 旋转重配置 ----
        final String vMime = isHevc ? "video/hevc" : "video/avc";
        Thread vdecThread = new Thread(new Runnable() {
            @Override
            public void run() {
                MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                MediaCodec dec = null;
                Surface boundSurface = null;
                int decVer = -1;
                long lastOutMs = System.currentTimeMillis();
                long lastInMs = System.currentTimeMillis();
                try {
                    while (running && alive.get()) {
                        int cw, ch, cver;
                        byte[] c0, c1;
                        synchronized (cfg) { cw = cfg.w; ch = cfg.h; cver = cfg.ver; c0 = cfg.csd0; c1 = cfg.csd1; }
                        Surface sf = surface;
                        if (dec != null && (sf == null || sf != boundSurface || decVer != cver)) {
                            Log.i(TAG, (decVer != cver ? "video cfg changed, reopen decoder " : "surface changed, rebind decoder ")
                                    + cw + "x" + ch);
                            needKey.set(true);
                            try { dec.stop(); } catch (Exception ignore) { }
                            try { dec.release(); } catch (Exception ignore) { }
                            dec = null;
                            boundSurface = null;
                            decVer = -1;
                            vq.requireKey();
                        }
                        if (dec == null) {
                            if (sf == null) {
                                Thread.sleep(20);
                                continue;
                            }
                            MediaCodec nd = null;
                            try {
                                MediaFormat fmt = MediaFormat.createVideoFormat(vMime, cw, ch);
                                if (c0 != null && c0.length > 0) fmt.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(c0));
                                if (c1 != null && c1.length > 0) fmt.setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(c1));
                                nd = MediaCodec.createDecoderByType(vMime);
                                nd.configure(fmt, sf, null, 0);
                                nd.start();
                                dec = nd;
                                boundSurface = sf;
                                decVer = cver;
                                lastOutMs = System.currentTimeMillis();
                                lastInMs = lastOutMs;
                                needKey.set(true);
                                Log.i(TAG, "video decoder started " + vMime + " " + cw + "x" + ch);
                            } catch (Exception e) {
                                Log.w(TAG, "video decoder open failed, retry", e);
                                if (nd != null) {
                                    try { nd.stop(); } catch (Exception ignore) { }
                                    try { nd.release(); } catch (Exception ignore) { }
                                }
                                dec = null;
                                boundSurface = null;
                                decVer = -1;
                                vq.requireKey();
                                try { Thread.sleep(300); } catch (InterruptedException ie) { break; }
                                continue;
                            }
                        }
                        try {
                            Frame f = vq.poll(15);
                            if (f != null) {
                                lastInMs = System.currentTimeMillis();
                                int inIdx = dec.dequeueInputBuffer(20000);
                                if (inIdx >= 0) {
                                    java.nio.ByteBuffer ib = dec.getInputBuffer(inIdx);
                                    if (ib != null && f.data.length <= ib.capacity()) {
                                        ib.clear();
                                        ib.put(f.data);
                                        dec.queueInputBuffer(inIdx, 0, f.data.length, f.ptsUs, 0);
                                    } else {
                                        Log.w(TAG, "frame too big " + f.data.length);
                                        dec.queueInputBuffer(inIdx, 0, 0, 0, 0);
                                        vq.requireKey();
                                    }
                                }
                            }
                            boolean gotOut = false;
                            while (true) {
                                int out = dec.dequeueOutputBuffer(bi, 0);
                                if (out >= 0) {
                                    gotOut = true;
                                    long pts = bi.presentationTimeUs;
                                    long a = lastAudioPtsUs.get();
                                    boolean show = !(hasAudio && pts > 0 && a > 0 && (a - pts) > SYNC_DROP_US);
                                    dec.releaseOutputBuffer(out, show);
                                } else {
                                    break;
                                }
                            }
                            long now = System.currentTimeMillis();
                            if (gotOut) {
                                lastOutMs = now;
                            } else if (now - lastOutMs > 4000 && now - lastInMs < 1000) {
                                Log.w(TAG, "video output stalled >4s with input, reopen decoder");
                                needKey.set(true);
                                try { dec.stop(); } catch (Exception ignore) { }
                                try { dec.release(); } catch (Exception ignore) { }
                                dec = null;
                                boundSurface = null;
                                vq.requireKey();
                            }
                        } catch (InterruptedException ie) {
                            break;
                        } catch (Exception e) {
                            Log.w(TAG, "video decode error, reopen decoder", e);
                            needKey.set(true);
                            vq.requireKey();
                            try { dec.stop(); } catch (Exception ignore) { }
                            try { dec.release(); } catch (Exception ignore) { }
                            dec = null;
                            boundSurface = null;
                            try { Thread.sleep(100); } catch (InterruptedException ie) { break; }
                        }
                    }
                } catch (InterruptedException ignore) {
                } finally {
                    if (dec != null) {
                        try { dec.stop(); } catch (Exception ignore) { }
                        try { dec.release(); } catch (Exception ignore) { }
                    }
                }
            }
        }, "vdec");

        // ---- 音频解码线程 ----
        Thread adecThread = null;
        if (hasAudio) {
            adecThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                    try {
                        while (running && alive.get()) {
                            Frame f = aq.poll(20, TimeUnit.MILLISECONDS);
                            if (f != null) {
                                int inIdx = adec.dequeueInputBuffer(30000);
                                if (inIdx >= 0) {
                                    java.nio.ByteBuffer ib = adec.getInputBuffer(inIdx);
                                    if (ib != null) {
                                        ib.clear();
                                        ib.put(f.data);
                                        adec.queueInputBuffer(inIdx, 0, f.data.length, f.ptsUs, 0);
                                    }
                                }
                            }
                            while (true) {
                                int out = adec.dequeueOutputBuffer(bi, 0);
                                if (out < 0) break;
                                java.nio.ByteBuffer ob = adec.getOutputBuffer(out);
                                if (ob != null && bi.size > 0) {
                                    byte[] pcm = new byte[bi.size];
                                    ob.position(bi.offset);
                                    ob.get(pcm, 0, bi.size);
                                    track.write(pcm, 0, bi.size);
                                }
                                adec.releaseOutputBuffer(out, false);
                            }
                        }
                    } catch (InterruptedException ie) {
                    } catch (Exception e) {
                        Log.w(TAG, "audio decode ended", e);
                    }
                }
            }, "adec");
        }

        reader.start();
        watchdog.start();
        if (fbThread != null) fbThread.start();
        vdecThread.start();
        if (adecThread != null) adecThread.start();

        // 等读线程结束（EOF / 看门狗 / 主动断开）
        reader.join();
        alive.set(false);
        interruptThreads(vdecThread, adecThread, fbThread, watchdog);
        try { vdecThread.join(2000); } catch (InterruptedException ignore) { }
        if (adecThread != null) {
            try { adecThread.join(2000); } catch (InterruptedException ignore) { }
        }
        if (adec != null) {
            try { adec.stop(); } catch (Exception ignore) { }
            try { adec.release(); } catch (Exception ignore) { }
        }
        if (track != null) {
            try { track.stop(); } catch (Exception ignore) { }
            try { track.release(); } catch (Exception ignore) { }
        }
        if (manualDisconnect) {
            manualDisconnect = false;
            return null;
        }
        return endReason.get();
    }

    private void interruptThreads(Thread... ts) {
        for (Thread t : ts) {
            if (t != null) t.interrupt();
        }
    }

    // AAC-LC AudioSpecificConfig (2 bytes)
    private static byte[] audioSpecificConfig(int sampleRate, int channels) {
        int[] rates = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350};
        int idx = 3;
        for (int i = 0; i < rates.length; i++) {
            if (rates[i] == sampleRate) {
                idx = i;
                break;
            }
        }
        int objectType = 2;
        int v = (objectType << 11) | (idx << 7) | (channels << 3);
        return new byte[]{(byte) ((v >> 8) & 0xFF), (byte) (v & 0xFF)};
    }

    private static void offerDrop(LinkedBlockingQueue<Frame> q, Frame d) {
        if (q.remainingCapacity() == 0) q.poll();
        q.offer(d);
    }

    @Override
    protected void onDestroy() {
        running = false;
        if (inst == this) inst = null;
        // v0.12.0：不在这里 stopService —— 接收端要常驻后台；界面被销毁/清任务后由 ReceiverService 看门狗自动重新拉起
        if (pulseAnim1 != null) pulseAnim1.cancel();
        if (pulseAnim2 != null) pulseAnim2.cancel();
        try { if (clientSocket != null) clientSocket.close(); } catch (Exception ignore) { }
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignore) { }
        try { if (discoverySocket != null) discoverySocket.close(); } catch (Exception ignore) { }
        try { if (updateServer != null) updateServer.close(); } catch (Exception ignore) { }
        try { if (httpPool != null) httpPool.shutdownNow(); } catch (Exception ignore) { }
        super.onDestroy();
    }
}
