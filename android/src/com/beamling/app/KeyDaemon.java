package com.beamling.app;

import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;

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
    private static final String TOKEN_FILE = "/data/misc/beamling_key_token";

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
