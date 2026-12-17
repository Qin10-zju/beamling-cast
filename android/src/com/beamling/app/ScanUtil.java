package com.beamling.app;

import java.net.URI;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Map;

/**
 * 解析投影仪等待页二维码内容（纯 Java，可在 JVM 单测）。
 *
 * 接收端二维码形如：
 *   http://192.168.1.50:8767/Beamling.apk?pin=1234
 * 同一张码：
 *  - 手机相机扫 → 浏览器打开该 URL，服务器忽略查询参数直接返回 APK（安装）；
 *  - App 内「扫码投屏」扫 → 解析出 IP / 端口 / 投屏码，自动填入并开始投屏。
 */
final class ScanUtil {

    static final class Parsed {
        final String ip;
        final int port;     // 投屏 TCP 端口（默认 8765）
        final String pin;   // 4 位投屏码；可能为空

        Parsed(String ip, int port, String pin) {
            this.ip = ip;
            this.port = port;
            this.pin = pin;
        }
    }

    private ScanUtil() { }

    static Parsed parse(String raw) {
        if (raw == null) return null;
        String text = raw.trim();
        if (text.isEmpty()) return null;

        // 兼容自定义格式：BEAMLING|ip|port|pin
        if (text.startsWith("BEAMLING|")) {
            String[] parts = text.split("\\|");
            String ip = parts.length > 1 ? parts[1].trim() : "";
            if (!isValidHost(ip)) return null;
            int port = 8765;
            try { if (parts.length > 2) port = Integer.parseInt(parts[2].trim()); } catch (Exception ignore) { }
            String pin = parts.length > 3 ? parts[3].trim() : "";
            if (!pin.matches("\\d{4}")) pin = "";
            return new Parsed(ip, port, pin);
        }

        URI uri;
        try {
            uri = new URI(text);
        } catch (Exception e) {
            return null;
        }
        String scheme = uri.getScheme();
        if (scheme == null) return null;
        boolean http = "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
        boolean beamling = "beamling".equalsIgnoreCase(scheme);
        if (!http && !beamling) return null;

        String host = uri.getHost();
        String path = uri.getPath() == null ? "" : uri.getPath();
        Map<String, String> q = query(uri.getRawQuery());

        if (!isValidHost(host)) return null;
        // 仅接受 Beamling 自己的二维码 / 带有参数的局域网址，避免误扫普通网页二维码
        boolean isBeamlingPath = path.contains("Beamling.apk") || path.contains("MiniCast.apk");
        boolean hasParams = q.containsKey("pin") || q.containsKey("port") || q.containsKey("ip");
        if (http && !isBeamlingPath && !hasParams && !isPrivateIpv4(host)) return null;

        String ip = host;
        if (q.containsKey("ip") && isValidHost(q.get("ip"))) ip = q.get("ip");
        int port = 8765;
        if (q.containsKey("port")) {
            try {
                int p = Integer.parseInt(q.get("port"));
                if (p > 0 && p < 65536) port = p;
            } catch (Exception ignore) { }
        }
        String pin = q.get("pin");
        if (pin == null) pin = q.get("code");
        if (pin == null || !pin.matches("\\d{4}")) pin = "";
        return new Parsed(ip, port, pin);
    }

    private static Map<String, String> query(String rawQuery) {
        Map<String, String> map = new HashMap<String, String>();
        if (rawQuery == null || rawQuery.isEmpty()) return map;
        for (String kv : rawQuery.split("&")) {
            int i = kv.indexOf('=');
            String k = i >= 0 ? kv.substring(0, i) : kv;
            String v = i >= 0 ? kv.substring(i + 1) : "";
            try {
                k = URLDecoder.decode(k, "UTF-8");
                v = URLDecoder.decode(v, "UTF-8");
            } catch (Exception ignore) { }
            map.put(k, v);
        }
        return map;
    }

    private static boolean isValidHost(String host) {
        if (host == null) return false;
        String h = host.trim();
        if (h.isEmpty() || h.length() > 253) return false;
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || c == '.' || c == '-' || c == ':';
            if (!ok) return false;
        }
        return true;
    }

    private static boolean isPrivateIpv4(String host) {
        if (host == null) return false;
        String[] p = host.split("\\.");
        if (p.length != 4) return false;
        int[] n = new int[4];
        try {
            for (int i = 0; i < 4; i++) {
                n[i] = Integer.parseInt(p[i]);
                if (n[i] < 0 || n[i] > 255) return false;
            }
        } catch (Exception e) {
            return false;
        }
        return n[0] == 10
                || (n[0] == 192 && n[1] == 168)
                || (n[0] == 172 && n[1] >= 16 && n[1] <= 31)
                || n[0] == 127;
    }
}
