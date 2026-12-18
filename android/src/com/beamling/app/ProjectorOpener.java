package com.beamling.app;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;

/**
 * v0.11.3：手机端统一的「启动 / 切回投影仪 Beamling」。
 *  1) 先调接收端 HTTP `GET /show?pin=`（Beamling 已在运行/后台时一步切回，投屏不中断）；
 *  2) 连不上（Beamling 没启动、8767 未监听）再走投影仪 root 辅助进程 KeyDaemon 的 LAN 端口 8768：
 *     发送 `LAUNCH pin=<4位投屏码>`，由它 `am start` 把接收界面拉起（PIN 校验 + 失败限速）。
 * 返回值：shown（已切回）/ launched（已启动）/ bad_pin / locked / no_helper（投影仪端版本旧或未装辅助）/ unreachable。
 */
final class ProjectorOpener {
    static final String SHOWN = "shown";
    static final String LAUNCHED = "launched";
    static final String BAD_PIN = "bad_pin";
    static final String LOCKED = "locked";
    static final String NO_HELPER = "no_helper";
    static final String UNREACHABLE = "unreachable";
    static final int WAKE_PORT = 8768;

    private ProjectorOpener() { }

    static boolean isOk(String result) {
        return SHOWN.equals(result) || LAUNCHED.equals(result);
    }

    static String friendly(String result) {
        if (SHOWN.equals(result)) return "已切回投影仪 Beamling 画面";
        if (LAUNCHED.equals(result)) return "已启动投影仪 Beamling（接收界面已打开）";
        if (BAD_PIN.equals(result)) return "投屏码不匹配，请在发送页更新投屏码";
        if (LOCKED.equals(result)) return "投屏码错误次数过多，投影仪已暂时锁定，请约 30 秒后再试";
        if (NO_HELPER.equals(result)) return "投影仪未运行 Beamling，且未安装启动辅助服务（投影仪端需 v0.11.3）";
        return "无法连接投影仪（可能已关机或不在同一 WiFi）";
    }

    static String open(String ip, int port, String pin) {
        if (ip == null || ip.isEmpty()) return UNREACHABLE;
        String p = pin == null ? "" : pin;
        // 1) 接收端 HTTP /show（App 正在运行：前台或后台）
        HttpURLConnection conn = null;
        try {
            String url = "http://" + ip + ":" + port + "/show?pin=" + URLEncoder.encode(p, "UTF-8");
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(900);
            conn.setReadTimeout(1600);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() == 200) {
                BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String l;
                while ((l = br.readLine()) != null) sb.append(l);
                br.close();
                String body = sb.toString();
                if (body.contains("\"ok\":true")) return SHOWN;
                if (body.contains("bad_pin")) return BAD_PIN;
            }
        } catch (Exception ignore) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        // 2) 投影仪 root 辅助进程 LAN 8768：未启动 Beamling 时由它 am start
        if (p.length() != 4) return UNREACHABLE;
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress(ip, WAKE_PORT), 1000);
            s.setSoTimeout(6000);
            s.getOutputStream().write(("LAUNCH pin=" + p + "\n").getBytes("UTF-8"));
            s.getOutputStream().flush();
            BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
            String r = br.readLine();
            if (r != null) {
                r = r.trim();
                if ("ok".equals(r)) return LAUNCHED;
                if ("bad_pin".equals(r)) return BAD_PIN;
                if ("locked".equals(r)) return LOCKED;
            }
            return UNREACHABLE;
        } catch (ConnectException ce) {
            return NO_HELPER;
        } catch (SocketTimeoutException te) {
            return UNREACHABLE;
        } catch (Exception e) {
            return UNREACHABLE;
        } finally {
            if (s != null) try { s.close(); } catch (Exception ignore) { }
        }
    }
}
