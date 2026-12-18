package com.beamling.app;

import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;

import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashMap;

/**
 * 独立的 root 辅助进程（v0.11.0）：由 init 服务在开机后启动，只监听 127.0.0.1:18768，
 * 把收到的 "<token>,<keycode>[,repeat]" 通过 InputManager 注入为按键事件。
 *
 * 仅用于手机遥控模拟器：普通应用没有 INJECT_EVENTS（signature-only）权限。
 * token 从 /data/misc/beamling_key_token 读取（root:10054 0640，仅 Beamling 可读），
 * 防止同机其他应用连本机端口乱注按键。类必须自包含（仅 framework + java.*）。
 */
public class KeyDaemon {
    public static final int PORT = 18768;
    /** LAN「启动/切回 Beamling」端口（v0.11.3）：投影仪未运行投屏软件时手机也能 am start 拉起接收界面 */
    public static final int WAKE_PORT = 8768;
    private static final String TAG = "BeamlingKeyD";
    private static final String TOKEN_FILE = "/data/misc/beamling_key_token";
    private static final String PREFS_FILE = "/data/data/com.beamling.app/shared_prefs/beamling_recv.xml";

    private static String readToken() {
        FileInputStream fis = null;
        try {
            File f = new File(TOKEN_FILE);
            if (!f.exists() || f.length() <= 0 || f.length() > 256) return null;
            fis = new FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int off = 0, r;
            while (off < b.length && (r = fis.read(b, off, b.length - off)) > 0) off += r;
            String t = new String(b, 0, off, "UTF-8").trim();
            return t.isEmpty() ? null : t;
        } catch (Throwable t) {
            return null;
        } finally {
            if (fis != null) try { fis.close(); } catch (Throwable ignore) { }
        }
    }

    private static volatile String cachedPin;
    private static volatile long pinReadAt;

    /** 读 App 保存的 4 位投屏码（root 可读 shared_prefs；5 秒缓存） */
    private static String readPin() {
        long now = android.os.SystemClock.elapsedRealtime();
        String p = cachedPin;
        if (p != null && now - pinReadAt < 5000) return p;
        FileInputStream fis = null;
        try {
            File f = new File(PREFS_FILE);
            if (!f.exists() || f.length() <= 0 || f.length() > 16384) return null;
            fis = new FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int off = 0, r;
            while (off < b.length && (r = fis.read(b, off, b.length - off)) > 0) off += r;
            String xml = new String(b, 0, off, "UTF-8");
            int i = xml.indexOf("name=\"pin\"");
            if (i < 0) return null;
            int v = xml.indexOf("value=\"", i);
            if (v < 0 || v + 11 > xml.length()) return null;
            String val = xml.substring(v + 7, v + 11);
            for (int k = 0; k < 4; k++) if (!Character.isDigit(val.charAt(k))) return null;
            cachedPin = val;
            pinReadAt = now;
            return val;
        } catch (Throwable t) {
            return null;
        } finally {
            if (fis != null) try { fis.close(); } catch (Throwable ignore) { }
        }
    }

    /** 失败限速：每 IP 60s 内错 5 次锁 30s（与接收端 PIN 限速同规则） */
    private static final HashMap<String, long[]> FAILS = new HashMap<String, long[]>();

    private static boolean isLocked(String ip, long now) {
        synchronized (FAILS) {
            long[] st = FAILS.get(ip);
            return st != null && st[2] > now;
        }
    }

    private static void recordFail(String ip, long now) {
        synchronized (FAILS) {
            long[] st = FAILS.get(ip);
            if (st == null || now - st[0] > 60000L) {
                FAILS.put(ip, new long[]{now, 1L, 0L});
            } else {
                st[1]++;
                if (st[1] >= 5) {
                    st[2] = now + 30000L;
                    st[1] = 0;
                    st[0] = now;
                }
            }
        }
    }

    private static boolean runAmStart() {
        try {
            // 注意：不要加 -f 0x10200000；实测从 root 辅助进程带 REORDER_TO_FRONT 启动新任务会落到
            // 非前台 Stack 导致界面在后台；普通 am start 在「进程被杀」与「后台任务」两种情况下都能拉起/切到前台
            Process p = Runtime.getRuntime().exec(new String[]{
                    "/system/bin/am", "start",
                    "-n", "com.beamling.app/.ReceiverActivity"});
            long deadline = System.currentTimeMillis() + 4000L;
            while (System.currentTimeMillis() < deadline) {
                try {
                    return p.exitValue() == 0;
                } catch (IllegalThreadStateException e) {
                    Thread.sleep(60);
                }
            }
            try { p.destroy(); } catch (Throwable ignore) { }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "am start failed", t);
            return false;
        }
    }

    private static String handleWake(Socket s) throws Exception {
        String ip = s.getInetAddress() == null ? "?" : s.getInetAddress().getHostAddress();
        s.setSoTimeout(2000);
        BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
        String line = r.readLine();
        if (line == null) return null;
        line = line.trim();
        long now = System.currentTimeMillis();
        if (isLocked(ip, now)) return "locked";
        int pi = line.indexOf("pin=");
        String pin = (pi >= 0 && pi + 8 <= line.length()) ? line.substring(pi + 4, pi + 8) : "";
        String actual = readPin();
        boolean valid = line.startsWith("LAUNCH") && actual != null && pin.length() == 4
                && pin.equals(actual) && pin.matches("[0-9]{4}");
        if (!valid) {
            recordFail(ip, now);
            Log.w(TAG, "wake bad pin from " + ip);
            return "bad_pin";
        }
        synchronized (FAILS) { FAILS.remove(ip); }
        boolean ok = runAmStart();
        Log.i(TAG, "wake launch by " + ip + " ok=" + ok);
        return ok ? "ok" : "err";
    }

    /** LAN 监听 0.0.0.0:8768：LAUNCH pin=NNNN → am start 把 Beamling 接收界面拉起/切回前台 */
    private static void startWakeServer() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                ServerSocket ss = null;
                try {
                    ss = new ServerSocket();
                    ss.setReuseAddress(true);
                    ss.bind(new InetSocketAddress("0.0.0.0", WAKE_PORT));
                    Log.i(TAG, "wake server listening on " + WAKE_PORT);
                    while (true) {
                        Socket s = null;
                        try {
                            s = ss.accept();
                            final Socket cs = s;
                            Thread h = new Thread(new Runnable() {
                                @Override public void run() {
                                    try {
                                        String resp = handleWake(cs);
                                        if (resp != null) {
                                            OutputStream os = cs.getOutputStream();
                                            os.write((resp + "\n").getBytes("UTF-8"));
                                            os.flush();
                                        }
                                    } catch (Throwable ignore) {
                                    } finally {
                                        try { cs.close(); } catch (Throwable ignore2) { }
                                    }
                                }
                            }, "wake-conn");
                            h.setDaemon(true);
                            h.start();
                        } catch (Throwable e) {
                            if (s != null) try { s.close(); } catch (Throwable ignore) { }
                        }
                    }
                } catch (Throwable e) {
                    Log.e(TAG, "wake server bind failed", e);
                }
            }
        }, "wake-lan");
        t.setDaemon(true);
        t.start();
    }

    public static void main(String[] args) {
        int port = PORT;
        if (args != null && args.length > 0) {
            try { port = Integer.parseInt(args[0]); } catch (Throwable ignore) { }
        }
        final String token = readToken();
        if (token == null) return; // 无 token 文件：不启动
        Object inputManager = null;
        Method inject = null;
        try {
            Class<?> imc = Class.forName("android.hardware.input.InputManager");
            inputManager = imc.getMethod("getInstance").invoke(null);
            inject = imc.getMethod("injectInputEvent", InputEvent.class, int.class);
        } catch (Throwable t) {
            return;
        }
        startWakeServer();
        ServerSocket ss = null;
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
            while (true) {
                Socket s = null;
                try {
                    s = ss.accept();
                    s.setSoTimeout(2500);
                    BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
                    OutputStream os = s.getOutputStream();
                    String line;
                    while ((line = r.readLine()) != null) {
                        line = line.trim();
                        if (line.isEmpty()) continue;
                        String[] p = line.split(",");
                        if (p.length < 2 || !token.equals(p[0].trim())) {
                            os.write("bad\n".getBytes("UTF-8"));
                            os.flush();
                            continue;
                        }
                        int code = -1, repeat = 1, gap = 0;
                        try {
                            code = Integer.parseInt(p[1].trim());
                            if (p.length > 2) repeat = Math.max(1, Math.min(20, Integer.parseInt(p[2].trim())));
                            if (p.length > 3) gap = Math.max(0, Math.min(500, Integer.parseInt(p[3].trim())));
                        } catch (Throwable ignore) { }
                        if (code <= 0) {
                            os.write("bad\n".getBytes("UTF-8"));
                            os.flush();
                            continue;
                        }
                        try {
                            // v0.11.2: 必须用 WAIT_FOR_FINISH(1) 同步注入 + SOURCE_KEYBOARD，否则非全局键
                            // （方向/OK/菜单/返回等）会被 InputDispatcher 以 "Asynchronous input event injection failed" 丢弃
                            if (code == 141 || code == 142) {
                                // v0.11.4 F+ / F- 手动对焦：厂商 PhoneWindowManager 在 ACTION_DOWN/重复事件
                                // （repeatCount<5）时写 sys.lzn.motor.action 并广播 action=1/2 让对焦参照图显示；
                                // 只有按下保持 >~100ms（Eostek 服务 100ms 轮询）才看得到参照图。模拟实体按键：
                                // DOWN(repeat 0) + 4 个重复 DOWN(repeat 1..4, 45ms 间隔) + UP，共约 200ms。
                                for (int i = 0; i < repeat; i++) {
                                    long dt = android.os.SystemClock.uptimeMillis();
                                    KeyEvent d0 = new KeyEvent(dt, dt, KeyEvent.ACTION_DOWN, code, 0, 0, -1, 0, 0);
                                    d0.setSource(InputDevice.SOURCE_KEYBOARD);
                                    inject.invoke(inputManager, d0, 1);
                                    Thread.sleep(12);
                                    for (int rc = 1; rc <= 4; rc++) {
                                        long t = android.os.SystemClock.uptimeMillis();
                                        KeyEvent ev = new KeyEvent(dt, t, KeyEvent.ACTION_DOWN, code, rc, 0, -1, 0, 0);
                                        ev.setSource(InputDevice.SOURCE_KEYBOARD);
                                        inject.invoke(inputManager, ev, 1);
                                        Thread.sleep(45);
                                    }
                                    long ut = android.os.SystemClock.uptimeMillis();
                                    KeyEvent up = new KeyEvent(dt, ut, KeyEvent.ACTION_UP, code, 0, 0, -1, 0, 0);
                                    up.setSource(InputDevice.SOURCE_KEYBOARD);
                                    inject.invoke(inputManager, up, 1);
                                    if (i + 1 < repeat) Thread.sleep(gap > 0 ? gap : 80);
                                }
                            } else {
                                for (int i = 0; i < repeat; i++) {
                                    long now = android.os.SystemClock.uptimeMillis();
                                    KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, 0, -1, 0, 0);
                                    down.setSource(InputDevice.SOURCE_KEYBOARD);
                                    inject.invoke(inputManager, down, 1);
                                    Thread.sleep(16);
                                    KeyEvent up = new KeyEvent(now, android.os.SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, 0, -1, 0, 0);
                                    up.setSource(InputDevice.SOURCE_KEYBOARD);
                                    inject.invoke(inputManager, up, 1);
                                    if (i + 1 < repeat) Thread.sleep(gap > 0 ? gap : 50);
                                }
                            }
                            os.write("ok\n".getBytes("UTF-8"));
                        } catch (Throwable t) {
                            os.write("err\n".getBytes("UTF-8"));
                        }
                        os.flush();
                    }
                } catch (Throwable ignore) {
                } finally {
                    if (s != null) {
                        try { s.close(); } catch (Throwable ignore) { }
                    }
                }
            }
        } catch (Throwable t) {
            // 端口被占用或绑定失败：退出
        } finally {
            if (ss != null) {
                try { ss.close(); } catch (Throwable ignore) { }
            }
        }
    }
}
