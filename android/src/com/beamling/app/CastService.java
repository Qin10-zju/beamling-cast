package com.beamling.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;

/**
 * Beamling 发送服务（v0.8.0）：
 *  - MediaProjection 录屏 → H.264/H.265 硬编 → TCP 8765
 *  - AudioPlaybackCapture 内录 → AAC 192k（绝不使用麦克风）
 *  - 每 500ms 发 type 6 心跳（v0.7）：手机静止屏不产帧也不会被接收端误判断线；旧接收端同样受益
 *  - codecId bit3 协商反馈：接收端 5Hz 回 36 字节状态包（延迟/队列深度/错误码/needKey/ping 回显）
 *      → 快速断线感知、人话错误、基于延迟与队列的码率自适应（ABR）、关键帧按需请求
 *  - 会话代次（generation）隔离：停止/重启互不干扰；停止时先关 socket 打断阻塞写
 *  - 旋转复用同一个 VirtualDisplay（Android 14+ 单次 create 限制）+ type 5 重配置
 */
public class CastService extends Service {
    private static final String TAG = "BeamlingS";
    private static final int MAGIC = 0x424C5354; // "BLST"
    private static final String CHANNEL_ID = "beamling";
    private static final int FB_MAGIC = 0x5A;

    static final String ACTION_STOP = "com.beamling.app.STOP";
    static final String ACTION_TOGGLE_MUTE = "com.beamling.app.TOGGLE_MUTE";

    // ---- 供 SenderActivity 轮询的状态（跨进程内静态）----
    static volatile boolean active = false;       // 服务在运行（含连接中）
    static volatile boolean connected = false;    // header 已发出，进入投屏
    static volatile long startedAt = 0L;
    static volatile long connectedAt = 0L;
    static volatile String peer = "";
    static volatile String lastError = null;
    static volatile int curW = 0, curH = 0, curBitrate = 0;
    /** 当前实际生效的画质档位（0=流畅 1=标准 2=超清）；投屏中切换后立即更新 */
    static volatile int curQuality = 1;
    /** UI 请求的档位，-1 表示无待处理请求；由投屏主循环消费（跨线程静态，服务单例） */
    private static volatile int pendingQuality = -1;
    static volatile boolean curAudio = false, curHevc = false;
    static volatile boolean muted = false;
    /** 端到端估算延迟 ms（来自反馈；无视频流/旧接收端时 -1） */
    static volatile int curLatencyMs = -1;
    static volatile int curRxQueue = 0;
    static volatile boolean curFeedback = false;
    static volatile long lastFeedbackAt = 0L; // 最近一次收到有效反馈包的 elapsedRealtime ms (0=尚未收到)

    private volatile boolean running = false;
    private volatile boolean stopping = false;
    private volatile int runGen = 0;
    private int cleanedGen = -1;

    private volatile Socket sock;
    private volatile MediaProjection projection;
    private volatile MediaCodec venc;
    private volatile MediaCodec aenc;
    private volatile AudioRecord audioRecord;
    private volatile VirtualDisplay vdisplay;
    private volatile boolean rotatePending = false;

    // ---- Android 14+（API 34）单应用共享：被捕获内容的实际尺寸/可见性（MediaProjection.Callback 回调）----
    /** 窗口/小窗尺寸变化可能连发多次回调，稳定这么久之后才重建编码器（防抖） */
    private static final long CONTENT_RESIZE_SETTLE_MS = 250;
    /** 收到过 onCapturedContentResize 后为 true：此后输出尺寸以 contentW×contentH 为准，不再看主屏方向 */
    private volatile boolean contentKnown = false;
    private volatile int contentW = 0, contentH = 0;
    private volatile boolean contentPending = false;
    private volatile long contentResizeAt = 0L;
    /** 被共享窗口当前是否可见（单应用被完全遮住/收起时为 false）；供 UI/调试用 */
    static volatile boolean capturedVisible = true;

    private final Object ioLock = new Object();

    // ABR 状态
    private volatile int baseBitrate = 0;
    private volatile int targetBitrate = 0;
    private volatile boolean bitrateParamOk = true;
    private volatile long lastKeyReqUs = 0L;
    private volatile int lastRttMs = -1;
    private volatile long lastVideoSentPtsUs = 0L;
    private int slowStreak = 0, fastStreak = 0;

    /** 投屏态切换画质：不中断会话 / 不重新申请录屏授权，主循环里重建编码器并下发 type5 重配置 */
    public static void requestQuality(int q) {
        if (!active || q < 0 || q > 2) return;
        // 点回「当前档位」时若已有待处理请求，应撤销它，否则会切到用户已经放弃的档位
        if (q == curQuality) {
            pendingQuality = -1;
            return;
        }
        pendingQuality = q;
    }

    /** UI 应显示的档位：有待处理请求时优先显示目标档位，避免主循环消费前的按钮回弹 */
    public static int requestedQuality() {
        int p = pendingQuality;
        return p >= 0 ? p : curQuality;
    }

    public static boolean qualityPending() {
        return pendingQuality >= 0;
    }

    /** 画质档位参数：{最大宽, 码率}（与 runCast 起始档位保持一致） */
    private static int[] qualityParams(int q, boolean hevc) {
        if (q == 0) return new int[]{720, hevc ? 3000000 : 4000000};
        if (q == 2) return new int[]{1080, hevc ? 10000000 : 14000000};
        return new int[]{1080, hevc ? 6000000 : 9000000};
    }

    private boolean alive(int gen) {
        return running && !stopping && runGen == gen;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(intent.getAction())) {
            stopCurrent();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE_MUTE.equals(intent.getAction())) {
            muted = !muted;
            try { startForegroundCompat(); } catch (Throwable ignore) { }
            return START_STICKY;
        }
        final int code = intent.getIntExtra("code", 0);
        final Intent data = intent.getParcelableExtra("data");
        final String ip = intent.getStringExtra("ip");
        final int port = intent.getIntExtra("port", 8765);
        final int quality = intent.getIntExtra("quality", 1);
        final int pin = intent.getIntExtra("pin", -1);
        if (ip == null || data == null) {
            lastError = "启动参数不完整，请重新开始投屏";
            stopSelf();
            return START_NOT_STICKY;
        }

        // 若上一个会话还没清理完（停止后立刻重连），先同步清干净，避免新旧资源/字段互踩
        if (runGen > 0) {
            stopping = true;
            running = false;
            closeSocket(sock);
            cleanup(runGen);
        }
        // 新会话代次
        final int gen = ++runGen;
        stopping = false;
        running = true;
        rotatePending = false;
        contentKnown = false;
        contentW = 0;
        contentH = 0;
        contentPending = false;
        capturedVisible = true;
        pendingQuality = -1;
        curQuality = quality;
        lastError = null;
        muted = false;
        connected = false;
        connectedAt = 0L;
        curLatencyMs = -1;
        lastRttMs = -1;
        curRxQueue = 0;
        curFeedback = false;
        lastFeedbackAt = 0L;
        lastVideoSentPtsUs = 0L;
        peer = ip + ":" + port;
        startedAt = System.currentTimeMillis();
        active = true;
        try {
            startForegroundCompat();
        } catch (Throwable e) {
            Log.e(TAG, "startForeground failed", e);
            lastError = "无法启动前台服务：" + e.getMessage();
            running = false;
            active = false;
            stopSelf();
            return START_NOT_STICKY;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                runCast(gen, code, data, ip, port, quality, pin);
            }
        }, "cast-main").start();
        return START_NOT_STICKY;
    }

    /** 停止当前会话：先关 socket 打断阻塞写，再等工作线程清理；旧版 ACTION_STOP 与通知栏停止都走这里 */
    private void stopCurrent() {
        stopping = true;
        running = false;
        int g = runGen;
        closeSocket(sock);
        cleanup(g);
        stopSelf();
    }

    private static void closeSocket(Socket s) {
        if (s == null) return;
        try { s.close(); } catch (Exception ignore) { }
    }

    private void startForegroundCompat() {
        int flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= android.app.PendingIntent.FLAG_IMMUTABLE;
        // v0.13.0：投屏通知由前台服务接管（点击回发送页），后台待命卡片撤掉；通知增加「遥控」动作
        SenderNotify.hideIdle(this);
        android.app.PendingIntent open = SenderNotify.openAppPI(this);
        android.app.PendingIntent stop = android.app.PendingIntent.getService(this, 1,
                new Intent(this, CastService.class).setAction(ACTION_STOP), flags);
        android.app.PendingIntent mute = android.app.PendingIntent.getService(this, 2,
                new Intent(this, CastService.class).setAction(ACTION_TOGGLE_MUTE), flags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Beamling 投屏", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            if (nm != null) nm.createNotificationChannel(ch);
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setContentTitle("Beamling 正在投屏")
                .setContentText("点击回到投屏控制 · 可随时停止")
                .setSmallIcon(R.drawable.ic_stat_cast)
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_dialog_dialer, "遥控", SenderNotify.openRemotePI(this)).build())
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_lock_silent_mode, muted ? "取消静音" : "静音", mute).build())
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel, "停止投屏", stop).build());
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }
    }

    private static byte[] toBytes(ByteBuffer b) {
        if (b == null) return new byte[0];
        byte[] out = new byte[b.remaining()];
        b.get(out);
        return out;
    }

    private static String feedbackError(int code) {
        switch (code) {
            case 1: return "投屏码错误，请核对投影仪屏幕上的 4 位数字";
            case 2: return "投影仪端版本过旧，请先升级接收端";
            case 3: return "投影仪正在被其他设备投屏，请稍后再试";
            case 4: return "投屏码尝试次数过多，请稍后再试";
            default: return "投影仪拒绝了本次连接";
        }
    }

    private static String friendlyError(Throwable e) {
        if (e == null) return "连接已中断";
        String m = e.getMessage() == null ? "" : e.getMessage();
        if (e instanceof SocketTimeoutException) return "连接投影仪超时，请确认接收端已打开并在同一 WiFi";
        if (e instanceof ConnectException) return "无法连接投影仪，请检查 IP 与接收端是否已打开";
        if (e instanceof java.io.EOFException
                || (e instanceof java.io.IOException && m.toLowerCase().contains("eof")))
            return "投影仪中断了连接（可能被其他设备占用或投屏码已变更）";
        if (m.contains("Broken pipe") || m.contains("Connection reset") || m.contains("ECONNRESET")
                || m.contains("EPIPE") || m.contains("Socket closed"))
            return "投影仪拒绝了连接或连接已断开（请检查投屏码、是否被其他设备占用）";
        if (m.isEmpty()) return e.toString();
        return m;
    }

    private void runCast(final int gen, int code, Intent data, String ip, int port, int quality, int pin) {
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mpm == null) throw new IOException("系统不支持录屏服务");
            MediaProjection mp = mpm.getMediaProjection(code, data);
            if (mp == null) throw new IOException("录屏授权已失效，请重新点击开始投屏");
            projection = mp;
            mp.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    if (gen == runGen && !stopping) {
                        stopping = true;
                        running = false;
                        if (lastError == null) lastError = "系统已停止本次录屏";
                        closeSocket(sock);
                        stopSelf();
                    }
                }

                // Android 14+：单应用共享/窗口模式变化（旋转、进悬浮小窗、拉大小窗）时，系统告知被捕获内容的
                // 实际像素尺寸。必须以它为准调整 VirtualDisplay/编码器尺寸，否则画面会被 letterbox 进旧的
                // 主屏（竖屏）画布——这就是「共享单个应用+小窗播放时投影仪仍是竖屏」的原因。
                @Override
                public void onCapturedContentResize(int width, int height) {
                    if (!alive(gen) || width <= 0 || height <= 0) return;
                    contentW = width;
                    contentH = height;
                    contentKnown = true;
                    contentPending = true;
                    contentResizeAt = android.os.SystemClock.uptimeMillis();
                }

                // Android 14+：被共享窗口被完全遮住/收起时 isVisible=false（可选提示，不影响采集循环）
                @Override
                public void onCapturedContentVisibilityChanged(boolean isVisible) {
                    if (capturedVisible != isVisible) Log.i(TAG, "captured content visible=" + isVisible);
                    capturedVisible = isVisible;
                }
            }, null);

            // ---- 画质档位：0=流畅 1=标准 2=超清（投屏中可通过 requestQuality 热切换）----
            final boolean useHevc = hasEncoder("video/hevc");
            final String vMime = useHevc ? "video/hevc" : "video/avc";
            int[] qp = qualityParams(quality, useHevc);
            int MAX_W = qp[0];
            final int V_BITRATE = qp[1];
            baseBitrate = V_BITRATE;
            targetBitrate = V_BITRATE;
            bitrateParamOk = true;
            slowStreak = 0;
            fastStreak = 0;

            final boolean withAudio = Build.VERSION.SDK_INT >= 29
                    && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            final int SAMPLE_RATE = 48000;
            final int CHANNELS = 2;
            final int densityDpi = getResources().getDisplayMetrics().densityDpi;

            curBitrate = V_BITRATE;
            curAudio = withAudio;
            curHevc = useHevc;

            if (!alive(gen)) return;

            Socket s0 = new Socket();
            try { s0.setSendBufferSize(256 * 1024); } catch (Exception ignore) { }
            try {
                s0.connect(new InetSocketAddress(ip, port), 8000);
            } catch (SocketTimeoutException te) {
                throw new IOException("连接投影仪超时：" + ip + " 无响应，请确认接收端已打开");
            } catch (ConnectException ce) {
                throw new IOException("无法连接投影仪（" + ip + ":" + port + "），请检查地址与接收端");
            }
            s0.setTcpNoDelay(true);
            sock = s0;
            if (!alive(gen)) {
                closeSocket(s0);
                return;
            }
            final DataOutputStream out = new DataOutputStream(s0.getOutputStream());
            final Object lock = ioLock;

            // 监听屏幕旋转：置标记，主循环里复用 VirtualDisplay 换 Surface + 重建编码器
            final DisplayManager dmgr = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int displayId) { }
                @Override public void onDisplayRemoved(int displayId) { }
                @Override
                public void onDisplayChanged(int displayId) {
                    if (displayId == android.view.Display.DEFAULT_DISPLAY && alive(gen)) rotatePending = true;
                }
            };
            if (dmgr != null) {
                try {
                    dmgr.registerDisplayListener(displayListener,
                            new android.os.Handler(android.os.Looper.getMainLooper()));
                } catch (Exception ignore) { }
            }

            boolean headerSent = false;
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            MediaCodec enc = null;
            Surface inputSurface = null;
            VirtualDisplay vd = null;
            int w = 0, h = 0;
            try {
                int[] sz0 = videoSize(MAX_W);
                w = sz0[0];
                h = sz0[1];
                curW = w;
                curH = h;
                enc = newVideoEncoder(vMime, w, h, targetBitrate);
                inputSurface = enc.createInputSurface();
                enc.start();
                venc = enc;
                try {
                    vd = mp.createVirtualDisplay("Beamling", w, h, densityDpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, inputSurface, null, null);
                    vdisplay = vd;
                } catch (Exception e) {
                    throw new IOException("创建虚拟屏幕失败：" + e.getMessage());
                }

                while (alive(gen)) {
                    boolean resizeDue = contentPending
                            && (android.os.SystemClock.uptimeMillis() - contentResizeAt) >= CONTENT_RESIZE_SETTLE_MS;
                    if (rotatePending || pendingQuality >= 0 || resizeDue) {
                        rotatePending = false;
                        if (resizeDue) contentPending = false;
                        boolean qualityChanged = false;
                        int reqQ = pendingQuality;
                        pendingQuality = -1;
                        if (reqQ >= 0 && reqQ != curQuality) {
                            int[] nqp = qualityParams(reqQ, useHevc);
                            MAX_W = nqp[0];
                            baseBitrate = nqp[1];
                            targetBitrate = nqp[1];
                            curBitrate = nqp[1];
                            bitrateParamOk = true;
                            slowStreak = 0;
                            fastStreak = 0;
                            curQuality = reqQ;
                            qualityChanged = true;
                            Log.i(TAG, "quality -> " + reqQ + " maxW=" + MAX_W + " bitrate=" + targetBitrate);
                        }
                        int[] nsz = videoSize(MAX_W);
                        int nw = nsz[0], nh = nsz[1];
                        // 分辨率变化（旋转/切到流畅）或画质切换都要重建编码器：
                        // 前者必须换 VirtualDisplay 尺寸，后者必须让新码率生效；两者都靠 type5 重配置通知接收端
                        boolean needRebuild = (nw != w || nh != h) || qualityChanged;
                        if (needRebuild) {
                            Log.i(TAG, "rebuild video pipeline " + w + "x" + h + " -> " + nw + "x" + nh
                                    + " q=" + qualityChanged + " br=" + targetBitrate);
                            MediaCodec nenc = null;
                            Surface nSurface = null;
                            try {
                                nenc = newVideoEncoder(vMime, nw, nh, targetBitrate);
                                nSurface = nenc.createInputSurface();
                                nenc.start();
                                // 复用同一个 VirtualDisplay（Android 14+ 单令牌只能 create 一次）
                                vd.setSurface(nSurface);
                                vd.resize(nw, nh, densityDpi);
                            } catch (Exception e) {
                                Log.w(TAG, "pipeline rebuild failed", e);
                                if (nenc != null) { try { nenc.stop(); } catch (Exception ignore) { } try { nenc.release(); } catch (Exception ignore) { } }
                                if (nSurface != null) { try { nSurface.release(); } catch (Exception ignore) { } }
                                throw e;
                            }
                            try { enc.stop(); } catch (Exception ignore) { }
                            try { enc.release(); } catch (Exception ignore) { }
                            try { inputSurface.release(); } catch (Exception ignore) { }
                            enc = nenc;
                            inputSurface = nSurface;
                            venc = enc;
                            w = nw;
                            h = nh;
                            curW = w;
                            curH = h;
                        }
                        continue;
                    }

                    int idx = enc.dequeueOutputBuffer(bi, 10000);
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        continue;
                    }
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat of = enc.getOutputFormat();
                        byte[] b0 = toBytes(of.getByteBuffer("csd-0"));
                        byte[] b1 = toBytes(of.getByteBuffer("csd-1"));
                        synchronized (lock) {
                            if (!headerSent) {
                                out.writeInt(MAGIC);
                                out.writeInt(w);
                                out.writeInt(h);
                                // codecId: bit0=HEVC, bit1=高清缓冲, bit2=带投屏码, bit3=支持反馈通道
                                out.writeInt((quality >= 1 ? 2 : 0) | (useHevc ? 1 : 0) | 4 | 8);
                                out.writeInt(b0.length);
                                if (b0.length > 0) out.write(b0);
                                out.writeInt(b1.length);
                                if (b1.length > 0) out.write(b1);
                                out.writeInt(withAudio ? 1 : 0);
                                if (withAudio) {
                                    out.writeInt(SAMPLE_RATE);
                                    out.writeInt(CHANNELS);
                                }
                                out.writeInt(pin);
                            } else {
                                // type 5 重配置：[w][h][len0][csd0][len1][csd1]
                                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                                DataOutputStream bd = new DataOutputStream(bo);
                                bd.writeInt(w);
                                bd.writeInt(h);
                                bd.writeInt(b0.length);
                                if (b0.length > 0) bd.write(b0);
                                bd.writeInt(b1.length);
                                if (b1.length > 0) bd.write(b1);
                                byte[] body = bo.toByteArray();
                                out.writeByte(5);
                                out.writeInt(body.length);
                                out.write(body);
                            }
                            out.flush();
                        }
                        if (!headerSent) {
                            headerSent = true;
                            connected = true;
                            connectedAt = System.currentTimeMillis();
                            Log.i(TAG, "header sent " + w + "x" + h + " audio=" + withAudio
                                    + " csd=" + b0.length + "/" + b1.length + " hevc=" + useHevc);
                            startFeedback(gen, s0);
                            startPing(gen, out, lock);
                            if (withAudio) {
                                try {
                                    startAudio(gen, out, lock, SAMPLE_RATE, CHANNELS);
                                } catch (Exception e) {
                                    Log.w(TAG, "startAudio failed", e);
                                }
                            }
                        } else {
                            Log.i(TAG, "reconfig sent " + w + "x" + h + " csd=" + b0.length + "/" + b1.length);
                        }
                        continue;
                    }
                    if (idx >= 0) {
                        try {
                            ByteBuffer buf = enc.getOutputBuffer(idx);
                            if (buf != null && bi.size > 0 && headerSent
                                    && (bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                byte[] d = new byte[bi.size];
                                buf.position(bi.offset);
                                buf.get(d, 0, bi.size);
                                long pts = System.nanoTime() / 1000L;
                                synchronized (lock) {
                                    out.writeByte(3);
                                    out.writeInt(d.length);
                                    out.writeLong(pts);
                                    out.write(d);
                                }
                                lastVideoSentPtsUs = pts;
                            }
                        } finally {
                            enc.releaseOutputBuffer(idx, false);
                        }
                    }
                }
            } finally {
                if (dmgr != null) {
                    try { dmgr.unregisterDisplayListener(displayListener); } catch (Exception ignore) { }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "cast ended", e);
            if ((lastError == null || lastError.isEmpty()) && !stopping) {
                lastError = friendlyError(e);
            }
        } finally {
            cleanup(gen);
        }
    }

    // ---------- 心跳：type 6，8 字节发送时刻（us，发送端单调时钟） ----------
    private void startPing(final int gen, final DataOutputStream out, final Object lock) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    while (alive(gen)) {
                        long pts = System.nanoTime() / 1000L;
                        synchronized (lock) {
                            out.writeByte(6);
                            out.writeInt(8);
                            out.writeLong(pts);
                            out.flush();
                        }
                        try { Thread.sleep(500); } catch (InterruptedException ignore) { break; }
                    }
                } catch (Exception e) {
                    if (alive(gen)) {
                        if (lastError == null || lastError.isEmpty()) lastError = "与投影仪的连接已断开";
                        running = false;
                        closeSocket(sock);
                    }
                }
            }
        }, "cast-ping");
        t.setDaemon(true);
        t.start();
    }

    // ---------- 反馈读线程：36 字节 0x5A 包 ----------
    private void startFeedback(final int gen, final Socket s) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    DataInputStream din = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    while (alive(gen)) {
                        byte magic = din.readByte();
                        if (magic != FB_MAGIC) throw new IOException("bad feedback magic " + magic);
                        // 收到首个有效反馈包后启用链路看门狗：接收端持续 200ms 一包；
                        // 若 4 秒收不到（WiFi 静默断开 / 投影仪退出且无 RST），主动判定中断并反馈到手机界面
                        if (s.getSoTimeout() != 4000) {
                            try { s.setSoTimeout(4000); } catch (Exception ignore) { }
                        }
                        int flags = din.readUnsignedByte();
                        din.readShort();               // reserved
                        int qdepth = din.readInt();
                        int err = din.readInt();
                        int videoAgeMs = din.readInt();
                        long pingEcho = din.readLong();
                        long lastVideoPts = din.readLong(); // 诊断保留
                        int sessionMs = din.readInt();      // 诊断保留

                        curFeedback = true;
                        lastFeedbackAt = SystemClock.elapsedRealtime();
                        curRxQueue = qdepth;

                        if ((flags & 2) != 0) {
                            // 接收端明确拒绝（如投屏码错误）→ 给出人话原因并结束
                            lastError = feedbackError(err);
                            running = false;
                            closeSocket(s);
                            Log.w(TAG, "rejected by receiver, err=" + err);
                            break;
                        }

                        long nowUs = System.nanoTime() / 1000L;
                        // 只有即时回包才带 pingEcho；周期包 pingEcho=0 → 沿用上次有效 RTT
                        if (pingEcho > 0) {
                            long r = nowUs - pingEcho;
                            if (r >= 0 && r < 2000000L) lastRttMs = (int) (r / 1000);
                        }
                        int rttForLat = lastRttMs;
                        int lat = -1;
                        if (videoAgeMs >= 0 && videoAgeMs < 1500) {
                            lat = videoAgeMs + (rttForLat >= 0 ? rttForLat / 2 : 0);
                        }
                        curLatencyMs = lat;
                        if ((flags & 4) != 0) requestSyncFrame(gen);
                        if (bitrateParamOk && lat >= 0) adaptBitrate(gen, lat, qdepth);
                    }
                } catch (Exception e) {
                    if (alive(gen)) {
                        if (lastError == null || lastError.isEmpty()) {
                            if (e instanceof SocketTimeoutException) {
                                lastError = "与投影仪的连接已中断（4 秒未收到投影仪反馈，请检查投影仪或 WiFi）";
                            } else {
                                lastError = "投影仪已断开连接（可能退出了接收端或 WiFi 断开）";
                            }
                        }
                        running = false;
                        closeSocket(s);
                    }
                }
            }
        }, "cast-fb");
        t.setDaemon(true);
        t.start();
    }

    /** 基于反馈延迟 + 接收队列的码率自适应：慢 0.6s 降档并要关键帧，稳 3s 回升 */
    private void adaptBitrate(int gen, int latencyMs, int qdepth) {
        MediaCodec enc = venc;
        if (enc == null || baseBitrate <= 0 || !bitrateParamOk) return;
        boolean slow = latencyMs > 350 || qdepth > 5;
        boolean fast = latencyMs < 130 && qdepth <= 1;
        if (slow) {
            fastStreak = 0;
            slowStreak++;
            if (slowStreak >= 3) {
                slowStreak = 0;
                int floor = baseBitrate * 45 / 100;
                if (targetBitrate > floor) {
                    int nt = Math.max(floor, (int) (targetBitrate * 0.85));
                    applyBitrate(enc, nt, true);
                }
            }
        } else if (fast) {
            slowStreak = 0;
            if (targetBitrate >= baseBitrate) { fastStreak = 0; return; }
            fastStreak++;
            if (fastStreak >= 15) {
                fastStreak = 0;
                int nt = Math.min(baseBitrate, (int) (targetBitrate * 1.15) + 100000);
                applyBitrate(enc, nt, false);
            }
        } else {
            slowStreak = 0;
            fastStreak = 0;
        }
    }

    private void applyBitrate(MediaCodec enc, int bitrate, boolean requestKey) {
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate);
            enc.setParameters(b);
            targetBitrate = bitrate;
            curBitrate = bitrate;
            Log.i(TAG, "abr bitrate -> " + bitrate);
            if (requestKey) requestSyncFrame(runGen);
        } catch (Throwable t) {
            bitrateParamOk = false;
            Log.w(TAG, "abr not supported by encoder, disabled", t);
        }
    }

    private void requestSyncFrame(int gen) {
        if (!alive(gen)) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastKeyReqUs < 350) return;
        lastKeyReqUs = now;
        MediaCodec enc = venc;
        if (enc == null) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            enc.setParameters(b);
            Log.i(TAG, "sync frame requested");
        } catch (Throwable ignore) { }
    }

    // ---------- 音频：系统内录（AudioPlaybackCapture）+ AAC，绝不使用麦克风 ----------
    private void startAudio(final int gen, final DataOutputStream out, final Object lock,
                            final int sampleRate, final int channels) throws Exception {
        if (Build.VERSION.SDK_INT < 29) return;

        AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build();

        AudioFormat af = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();

        int minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf * 4, 16384);
        final AudioRecord innerRec = new AudioRecord.Builder()
                .setAudioFormat(af)
                .setAudioPlaybackCaptureConfig(cfg)
                .setBufferSizeInBytes(bufSize)
                .build();
        innerRec.startRecording();
        audioRecord = innerRec;

        MediaFormat aformat = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, channels);
        aformat.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        aformat.setInteger(MediaFormat.KEY_BIT_RATE, 192000);
        aformat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536);
        final MediaCodec aencLocal = MediaCodec.createEncoderByType("audio/mp4a-latm");
        aencLocal.configure(aformat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        aencLocal.start();
        aenc = aencLocal;

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] pcm = new byte[4096];
                long ptsUs = 0;
                int errCount = 0;
                MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                try {
                    while (alive(gen)) {
                        int n = innerRec.read(pcm, 0, pcm.length);
                        if (n < 0) {
                            // 错误码（-3/-6 等）：避免空转死循环
                            errCount++;
                            if (errCount > 25) break;
                            try { Thread.sleep(20); } catch (InterruptedException ie) { break; }
                            continue;
                        }
                        if (n == 0) continue;
                        errCount = 0;

                        int inIdx = aencLocal.dequeueInputBuffer(10000);
                        if (inIdx >= 0) {
                            ByteBuffer ib = aencLocal.getInputBuffer(inIdx);
                            if (ib != null) {
                                ib.clear();
                                int copy = Math.min(n, ib.remaining());
                                ib.put(pcm, 0, copy);
                                aencLocal.queueInputBuffer(inIdx, 0, copy, ptsUs, 0);
                                ptsUs += (long) (copy * 1000000L / (sampleRate * channels * 2));
                            } else {
                                aencLocal.queueInputBuffer(inIdx, 0, 0, ptsUs, 0);
                            }
                        }
                        while (true) {
                            int idx = aencLocal.dequeueOutputBuffer(bi, 0);
                            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                            if (idx < 0) break;
                            ByteBuffer ob = aencLocal.getOutputBuffer(idx);
                            if (ob != null && bi.size > 0
                                    && (bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                byte[] d = new byte[bi.size];
                                ob.position(bi.offset);
                                ob.get(d, 0, bi.size);
                                if (!muted && alive(gen)) {
                                    long pts = System.nanoTime() / 1000L;
                                    synchronized (lock) {
                                        out.writeByte(4);
                                        out.writeInt(d.length);
                                        out.writeLong(pts);
                                        out.write(d);
                                    }
                                }
                            }
                            aencLocal.releaseOutputBuffer(idx, false);
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "audio loop ended", e);
                }
            }
        }, "cast-audio");
        t.setDaemon(true);
        t.start();
    }

    private MediaFormat baseVideoFormat(String vMime, int w, int h, int bitrate) {
        MediaFormat vf = MediaFormat.createVideoFormat(vMime, w, h);
        vf.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        vf.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        vf.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        vf.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        return vf;
    }

    /** 新建低延迟编码器：首选低延迟参数 + CBR；若 configure 被厂商拒绝则回退基础参数 */
    private MediaCodec newVideoEncoder(String vMime, int w, int h, int bitrate) throws Exception {
        MediaCodec enc = MediaCodec.createEncoderByType(vMime);
        MediaFormat vf = baseVideoFormat(vMime, w, h, bitrate);
        try {
            vf.setInteger(MediaFormat.KEY_LATENCY, 1);
            vf.setInteger(MediaFormat.KEY_OPERATING_RATE, 30);
            vf.setInteger(MediaFormat.KEY_PRIORITY, 0);
            vf.setInteger("prepend-sps-pps-to-idr-frames", 1);
            try {
                vf.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            } catch (Throwable ignore) { }
            enc.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return enc;
        } catch (Exception e) {
            Log.w(TAG, "encoder low-latency config rejected, fallback basic: " + e);
            try { enc.release(); } catch (Exception ignore) { }
            MediaCodec enc2 = MediaCodec.createEncoderByType(vMime);
            enc2.configure(baseVideoFormat(vMime, w, h, bitrate), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return enc2;
        }
    }

    /** 按当前被捕获内容计算输出尺寸：优先用 Android 14+ onCapturedContentResize 回调的内容尺寸（单应用共享/小窗），
     *  否则按主屏显示方向；长边不超过 maxW，取偶数 */
    private int[] videoSize(int maxW) {
        int sw = 0, sh = 0;
        if (contentKnown && contentW > 0 && contentH > 0) {
            sw = contentW;
            sh = contentH;
        } else {
            try {
                DisplayManager dmgr = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
                android.view.Display d = dmgr != null ? dmgr.getDisplay(android.view.Display.DEFAULT_DISPLAY) : null;
                if (d != null) {
                    android.graphics.Point p = new android.graphics.Point();
                    d.getRealSize(p);
                    sw = p.x;
                    sh = p.y;
                }
            } catch (Throwable ignore) { }
            if (sw <= 0 || sh <= 0) {
                DisplayMetrics dmx = getResources().getDisplayMetrics();
                sw = dmx.widthPixels > 0 ? dmx.widthPixels : 1080;
                sh = dmx.heightPixels > 0 ? dmx.heightPixels : 1920;
            }
        }
        int longEdge = Math.max(sw, sh);
        float scale = longEdge > maxW ? (float) maxW / longEdge : 1f;
        int w = Math.max(2, Math.round(sw * scale));
        int h = Math.max(2, Math.round(sh * scale));
        if (w % 2 == 1) w--;
        if (h % 2 == 1) h--;
        return new int[]{w, h};
    }

    private static boolean hasEncoder(String mime) {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (!info.isEncoder()) continue;
                for (String t : info.getSupportedTypes()) {
                    if (t.equalsIgnoreCase(mime)) return true;
                }
            }
        } catch (Throwable ignore) { }
        return false;
    }

    /** 幂等清理：先关 socket（打断写阻塞），再释放编码器/录音/虚拟屏/投影 */
    private synchronized void cleanup(int gen) {
        if (cleanedGen == gen) return;
        cleanedGen = gen;

        Socket s = sock;
        sock = null;
        closeSocket(s);

        MediaCodec e = venc;
        venc = null;
        if (e != null) {
            try { e.stop(); } catch (Exception ignore) { }
            try { e.release(); } catch (Exception ignore) { }
        }
        MediaCodec a = aenc;
        aenc = null;
        if (a != null) {
            try { a.stop(); } catch (Exception ignore) { }
            try { a.release(); } catch (Exception ignore) { }
        }
        AudioRecord r = audioRecord;
        audioRecord = null;
        if (r != null) {
            try { r.stop(); } catch (Exception ignore) { }
            try { r.release(); } catch (Exception ignore) { }
        }
        VirtualDisplay vd = vdisplay;
        vdisplay = null;
        if (vd != null) {
            try { vd.release(); } catch (Exception ignore) { }
        }
        MediaProjection p = projection;
        projection = null;
        if (p != null) {
            try { p.stop(); } catch (Exception ignore) { }
        }
        if (gen == runGen) {
            running = false;
            active = false;
            connected = false;
            curW = 0; curH = 0; curBitrate = 0;
            pendingQuality = -1;
            curAudio = false; curHevc = false;
            curLatencyMs = -1; curRxQueue = 0; curFeedback = false;
            contentKnown = false; contentW = 0; contentH = 0; contentPending = false;
            capturedVisible = true;
        }
    }

    @Override
    public void onDestroy() {
        stopping = true;
        running = false;
        closeSocket(sock);
        cleanup(runGen);
        // v0.13.0：投屏结束（如从通知栏点「停止投屏」）时 App 在后台 → 切回后台待命快捷卡片
        if (!SenderActivity.uiVisible) SenderNotify.showIdle(this);
        super.onDestroy();
    }
}
