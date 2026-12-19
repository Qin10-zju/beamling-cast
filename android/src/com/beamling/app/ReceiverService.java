package com.beamling.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 接收端常驻前台服务（v0.8.2）：
 *  - 提升进程优先级，尽量在厂商「轻休眠/待机」清后台时存活（lightsleep 模式 Wi-Fi/ADB 仍在线）；
 *  - 持有 WifiLock（HIGH_PERF），待机时保持 Wi-Fi 射频与接收包唤醒能力；
 *  - 投屏连接到来时用带 ACQUIRE_CAUSES_WAKEUP 的 WakeLock 点亮屏幕并保持到会话结束。
 *
 * v0.12.0 起兼做接收端看门狗：接收界面 ReceiverActivity（承载 TCP 8765 + UDP 8766 + HTTP 8767 监听）
 * 被系统/厂商清掉（清任务、Activity 回收等）时，只要进程还在且屏幕可交互，服务会自动把它重新拉起
 * （优先走投影仪 root 辅助进程 KeyDaemon 的 8768 LAUNCH = am start，绕过后台启动限制；失败再退回
 * 普通 startActivity）；开机/应用更新后的自启由 BootReceiver 拉起本服务，再由看门狗拉起界面。
 */
public class ReceiverService extends Service {
    private static final String TAG = "BeamlingR";
    private static final String CHANNEL_ID = "beamling_recv";
    private static final int NOTIF_ID = 101;

    /** 看门狗检查间隔 / 两次拉起请求的最小间隔（避免异常时死循环狂拉） */
    private static final long GUARD_INTERVAL_MS = 1000L;
    private static final long GUARD_LAUNCH_COOLDOWN_MS = 4000L;
    /** KeyDaemon 的 LAN「LAUNCH」端口（与 ReceiverActivity.requestLocalWake 同一机制） */
    private static final int KEYD_WAKE_PORT = 8768;

    private static volatile ReceiverService instance;

    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock castWakeLock;

    private volatile boolean guardRunning = true;
    private Thread guardThread;
    private long lastLaunchAttemptMs = 0;

    static void start(Context ctx) {
        try {
            Intent i = new Intent(ctx, ReceiverService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Exception e) {
            Log.w(TAG, "ReceiverService.start failed", e);
        }
    }

    static void stop(Context ctx) {
        try { ctx.stopService(new Intent(ctx, ReceiverService.class)); } catch (Exception ignore) { }
    }

    /** 收到投屏连接时调用：点亮并保持屏幕（配合 ReceiverActivity 的 bringToFront）。 */
    static void wakeForCast() {
        ReceiverService s = instance;
        if (s == null || s.castWakeLock == null) return;
        try {
            s.castWakeLock.acquire(4 * 60 * 60 * 1000L);
            Log.i(TAG, "cast wake lock acquired");
        } catch (Exception e) {
            Log.w(TAG, "wakeForCast failed", e);
        }
    }

    /** 仅唤醒（如 HTTP /wake）：点亮屏幕 30 秒，若随后有投屏会话会再续期。 */
    static void wakeTemporarily() {
        ReceiverService s = instance;
        if (s == null || s.castWakeLock == null) return;
        try {
            s.castWakeLock.acquire(30_000L);
            Log.i(TAG, "temporary wake lock acquired");
        } catch (Exception e) {
            Log.w(TAG, "wakeTemporarily failed", e);
        }
    }

    static void releaseCastWake() {
        ReceiverService s = instance;
        if (s == null || s.castWakeLock == null) return;
        try {
            if (s.castWakeLock.isHeld()) s.castWakeLock.release();
        } catch (Exception ignore) { }
    }

    static boolean isAlive() {
        return instance != null;
    }

    /**
     * 重新拉起接收界面（ReceiverActivity）。
     * ① 投影仪：root 辅助进程 KeyDaemon 监听 127.0.0.1:8768，`LAUNCH pin=NNNN` 会 `am start -n
     *    com.beamling.app/.ReceiverActivity`，不受后台启动 Activity 限制；
     * ② 其他设备 / KeyDaemon 不可用：退回普通 startActivity（Android 9 及以下有效）。
     */
    static boolean launchReceiver(Context ctx) {
        String pin = "";
        try {
            pin = String.valueOf(ctx.getSharedPreferences("beamling_recv", MODE_PRIVATE).getInt("pin", 0));
        } catch (Throwable ignore) { }
        if (pin.length() == 4 && pin.matches("[0-9]{4}")) {
            Socket s = null;
            try {
                s = new Socket();
                s.connect(new InetSocketAddress("127.0.0.1", KEYD_WAKE_PORT), 250);
                s.setSoTimeout(1800);
                OutputStream os = s.getOutputStream();
                os.write(("LAUNCH pin=" + pin + "\n").getBytes("UTF-8"));
                os.flush();
                BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
                String r = br.readLine();
                if (r != null && "ok".equals(r.trim())) {
                    Log.i(TAG, "launchReceiver via keyd ok");
                    return true;
                }
                Log.w(TAG, "launchReceiver keyd resp=" + r);
            } catch (Throwable ignore) {
            } finally {
                if (s != null) try { s.close(); } catch (Throwable ignore2) { }
            }
        }
        try {
            Intent i = new Intent(ctx, ReceiverActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            ctx.startActivity(i);
            Log.i(TAG, "launchReceiver via startActivity");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "launchReceiver startActivity failed", t);
            return false;
        }
    }

    private boolean isInteractive() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm == null || pm.isInteractive();
        } catch (Throwable t) {
            return true;
        }
    }

    /** 看门狗线程：接收界面不在（被清任务/被回收）且屏幕可交互时，自动把它拉回来（间隔 ≥4s 防抖） */
    private void startGuard() {
        guardRunning = true;
        guardThread = new Thread(new Runnable() {
            @Override public void run() {
                Log.i(TAG, "receiver guard started");
                while (guardRunning) {
                    try {
                        Thread.sleep(GUARD_INTERVAL_MS);
                    } catch (InterruptedException ie) {
                        if (!guardRunning) break;
                    }
                    try {
                        if (ReceiverActivity.isAlive()) {
                            lastLaunchAttemptMs = 0;
                            continue;
                        }
                        // 息屏/轻休眠期间不拉起界面（避免意外点亮屏幕）；亮屏后下一轮检查会补上
                        if (!isInteractive()) continue;
                        long now = SystemClock.elapsedRealtime();
                        if (now - lastLaunchAttemptMs < GUARD_LAUNCH_COOLDOWN_MS) continue;
                        lastLaunchAttemptMs = now;
                        Log.i(TAG, "receiver activity missing, relaunching (guard)");
                        launchReceiver(getApplicationContext());
                    } catch (Throwable t) {
                        try { Log.w(TAG, "guard loop error", t); } catch (Throwable ignore) { }
                    }
                }
                Log.i(TAG, "receiver guard stopped");
            }
        }, "recv-guard");
        guardThread.setDaemon(true);
        guardThread.start();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(new NotificationChannel(
                        CHANNEL_ID, "Beamling 接收端", NotificationManager.IMPORTANCE_LOW));
            }
            Intent open = new Intent(this, ReceiverActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (android.os.Build.VERSION.SDK_INT >= 23) piFlags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);
            Notification n = new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_cast)
                    .setContentTitle("Beamling 正在等待投屏")
                    .setContentText("待机时保持网络；收到投屏会自动点亮屏幕")
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .build();
            startForeground(NOTIF_ID, n);
        } catch (Exception e) {
            Log.w(TAG, "startForeground failed", e);
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Beamling:recv");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "wifi lock failed", e);
        }
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                castWakeLock = pm.newWakeLock(
                        PowerManager.FULL_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP
                                | PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ON_AFTER_RELEASE,
                        "Beamling:cast");
                castWakeLock.setReferenceCounted(false);
            }
        } catch (Exception e) {
            Log.w(TAG, "wake lock init failed", e);
        }
        Log.i(TAG, "ReceiverService started");
        startGuard();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 服务被系统杀掉后由 START_STICKY 自动重建 → 看门狗会把接收界面重新拉起
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        Log.i(TAG, "onTaskRemoved: schedule receiver relaunch");
        // 任务被划掉/清后台：等界面 onDestroy 收尾后立刻拉起（看门狗兜底）
        new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(300); } catch (InterruptedException ignore) { }
                try {
                    if (ReceiverActivity.isAlive() || !isInteractive()) return;
                    Log.i(TAG, "task removed, relaunching receiver");
                    launchReceiver(getApplicationContext());
                } catch (Throwable ignore) { }
            }
        }, "recv-relaunch").start();
    }

    @Override
    public void onDestroy() {
        guardRunning = false;
        if (guardThread != null) guardThread.interrupt();
        try { if (castWakeLock != null && castWakeLock.isHeld()) castWakeLock.release(); } catch (Exception ignore) { }
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignore) { }
        if (instance == this) instance = null;
        Log.i(TAG, "ReceiverService stopped");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}