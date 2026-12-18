package com.beamling.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 手机遥控模拟器（v0.11.0）：把实体遥控器按键通过接收端 HTTP `/key` 注入投影仪。
 * 支持方向键 OK/返回/主页/菜单/音量/静音/电源/信号源/自动对焦；方向与音量可长按连发。
 * 依赖投影仪侧接收端具备按键注入能力（当前投影仪已配置 su 仅允许 Beamling 执行 + KeyDaemon）。
 */
public class RemoteActivity extends Activity {
    public static final String EXTRA_IP = "ip";
    public static final String EXTRA_PIN = "pin";
    public static final String EXTRA_NAME = "name";
    public static final String EXTRA_PORT = "port";

    private static final int K_HOME = 3;
    private static final int K_BACK = 4;
    private static final int K_UP = 19;
    private static final int K_DOWN = 20;
    private static final int K_LEFT = 21;
    private static final int K_RIGHT = 22;
    private static final int K_OK = 23;
    private static final int K_VOL_UP = 24;
    private static final int K_VOL_DOWN = 25;
    private static final int K_POWER = 26;
    private static final int K_MENU = 82;
    private static final int K_MUTE = 164;
    private static final int K_SOURCE = 178;
    private static final int K_VOICE = 219;
    private static final int K_SETTINGS = 2005;

    private String ip;
    private String pin;
    private String name;
    private int port = 8767;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private TextView status;
    private final Runnable clearStatus = new Runnable() {
        @Override public void run() {
            if (status != null) status.setText("点按发送按键 · 方向/音量可长按连发");
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        getWindow().setNavigationBarColor(Ui.BG);

        Intent it = getIntent();
        ip = it != null ? it.getStringExtra(EXTRA_IP) : null;
        pin = it != null ? it.getStringExtra(EXTRA_PIN) : null;
        name = it != null ? it.getStringExtra(EXTRA_NAME) : null;
        port = it != null ? it.getIntExtra(EXTRA_PORT, 8767) : 8767;
        if (ip == null) ip = "";
        if (pin == null) pin = "";
        if (name == null) name = "";

        FrameLayout root = new FrameLayout(this);
        root.addView(new BackdropView(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        scroll.setBackgroundColor(Color.TRANSPARENT);

        LinearLayout content = Ui.col(this);
        int w = Math.min(getResources().getDisplayMetrics().widthPixels, Ui.dp(this, 440));
        content.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 28));
        scroll.addView(content, new FrameLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL));

        // ---- 顶栏 ----
        LinearLayout top = Ui.row(this);
        TextView back = compact("‹ 返回", 0xFFCBD5E1);
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        top.addView(back);
        TextView title = Ui.text(this, "遥控器", 20, Ui.TEXT, Ui.W_BOLD);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = Ui.dp(this, 12);
        top.addView(title, tlp);
        TextView dev = Ui.text(this, "投影仪", 12, Ui.SUB, Ui.W_REG);
        dev.setMaxLines(1);
        top.addView(dev);
        content.addView(top);
        if (!name.isEmpty()) dev.setText(name);

        String sub = ip + ":" + port + (pin.length() == 4 ? " · 投屏码已验证" : " · 未设置投屏码");
        TextView subTv = Ui.text(this, sub, 11.5f, Ui.MUTED, Ui.W_REG);
        content.addView(subTv, Ui.mt(this, 6));

        status = Ui.text(this, "点按发送按键 · 方向/音量可长按连发", 12, 0xFF9DBBFF, Ui.W_REG);
        status.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        status.setBackground(Ui.roundStroke(this, 0xCC101725, 12, 1, Ui.STROKE));
        content.addView(status, Ui.mt(this, 12));

        // ---- 电源 / 信号源 / 语音 ----
        LinearLayout row1 = Ui.row(this);
        row1.addView(keyButton("电源", K_POWER, true), weight(0, 1f));
        row1.addView(keyButton("信号源", K_SOURCE, false), weight(8, 1f));
        row1.addView(keyButton("设置", K_SETTINGS, false), weight(8, 1f));
        content.addView(row1, Ui.mt(this, 14));

        // ---- 方向键 ----
        LinearLayout dpadCard = Ui.card(this);
        dpadCard.setPadding(Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14));
        LinearLayout rUp = Ui.row(this);
        rUp.setGravity(Gravity.CENTER);
        rUp.addView(new View(this), new LinearLayout.LayoutParams(Ui.dp(this, 84), 1));
        rUp.addView(padButton("▲", K_UP, true), new LinearLayout.LayoutParams(Ui.dp(this, 84), Ui.dp(this, 62)));
        rUp.addView(new View(this), new LinearLayout.LayoutParams(Ui.dp(this, 84), 1));
        dpadCard.addView(rUp);
        LinearLayout rMid = Ui.row(this);
        rMid.setGravity(Gravity.CENTER);
        rMid.addView(padButton("◀", K_LEFT, true), new LinearLayout.LayoutParams(Ui.dp(this, 84), Ui.dp(this, 84)));
        TextView ok = padButton("OK", K_OK, true);
        ok.setTextSize(18);
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(Ui.dp(this, 84), Ui.dp(this, 84));
        okLp.setMargins(Ui.dp(this, 8), 0, Ui.dp(this, 8), 0);
        rMid.addView(ok, okLp);
        rMid.addView(padButton("▶", K_RIGHT, true), new LinearLayout.LayoutParams(Ui.dp(this, 84), Ui.dp(this, 84)));
        dpadCard.addView(rMid, Ui.mt(this, 8));
        LinearLayout rDown = Ui.row(this);
        rDown.setGravity(Gravity.CENTER);
        rDown.addView(new View(this), new LinearLayout.LayoutParams(Ui.dp(this, 84), 1));
        rDown.addView(padButton("▼", K_DOWN, true), new LinearLayout.LayoutParams(Ui.dp(this, 84), Ui.dp(this, 62)));
        rDown.addView(new View(this), new LinearLayout.LayoutParams(Ui.dp(this, 84), 1));
        dpadCard.addView(rDown, Ui.mt(this, 8));
        content.addView(dpadCard, Ui.mt(this, 14));

        // ---- 返回 / 主页 / 菜单 ----
        LinearLayout row3 = Ui.row(this);
        row3.addView(keyButton("返回", K_BACK, false), weight(0, 1f));
        row3.addView(keyButton("主页", K_HOME, false), weight(8, 1f));
        row3.addView(keyButton("菜单", K_MENU, false), weight(8, 1f));
        content.addView(row3, Ui.mt(this, 12));

        // ---- 音量 / 静音 ----
        LinearLayout row4 = Ui.row(this);
        row4.addView(keyButton("音量 +", K_VOL_UP, false, true), weight(0, 1f));
        row4.addView(keyButton("静音", K_MUTE, false), weight(8, 1f));
        row4.addView(keyButton("音量 −", K_VOL_DOWN, false, true), weight(8, 1f));
        content.addView(row4, Ui.mt(this, 12));

        // ---- 自动对焦（HTTP /focus，免 root 也能用）----
        TextView focus = Ui.secondaryButton(this, "自动对焦（约 10–20 秒）", Ui.TEXT);
        focus.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        focus.setTextSize(14);
        focus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendFocus(); }
        });
        content.addView(focus, Ui.mt(this, 12));

        TextView note = Ui.text(this, "电源/方向/音量等按键需投影仪端允许 Beamling 注入按键（当前投影仪已配置）；若投影仪处于关机断网状态，网络遥控无法唤醒，需用实体遥控器开机。",
                11, Ui.MUTED, Ui.W_REG);
        note.setGravity(Gravity.CENTER);
        content.addView(note, Ui.mt(this, 14));

        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    private LinearLayout.LayoutParams weight(int leftDp, float w) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
        if (leftDp > 0) lp.leftMargin = Ui.dp(this, leftDp);
        return lp;
    }

    /** 圆角按键（返回/电源/方向等） */
    private TextView compact(String text, int color) {
        TextView b = Ui.text(this, text, 14, color, Ui.W_MED);
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        b.setBackground(Ui.ripple(this, Ui.roundStroke(this, Ui.CARD2, 12, 1, Ui.STROKE), 12, 0x33FFFFFF));
        b.setClickable(true);
        return b;
    }

    private TextView keyButton(String label, final int code, boolean danger) {
        return keyButton(label, code, danger, false);
    }

    private TextView keyButton(String label, final int code, boolean danger, boolean repeatable) {
        TextView b = Ui.text(this, label, 14.5f, danger ? 0xFFFFE4E4 : Ui.TEXT, Ui.W_MED);
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14));
        GradientDrawable normal = danger
                ? Ui.roundStroke(this, 0xFF3A1A22, 14, 1, 0xFF5B2430)
                : Ui.roundStroke(this, Ui.CARD2, 14, 1, Ui.STROKE);
        b.setBackground(Ui.ripple(this, normal, 14, 0x33FFFFFF));
        b.setClickable(true);
        if (repeatable) {
            bindRepeat(b, code);
        } else {
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { sendKey(code, 1, labelFor(code)); }
            });
        }
        return b;
    }

    private TextView padButton(String label, final int code, boolean repeatable) {
        TextView b = Ui.text(this, label, 20, Ui.TEXT, Ui.W_MED);
        b.setGravity(Gravity.CENTER);
        b.setBackground(Ui.ripple(this, Ui.roundStroke(this, Ui.CARD2, 18, 1, Ui.STROKE), 18, 0x44FFFFFF));
        b.setClickable(true);
        if (repeatable) bindRepeat(b, code);
        else b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendKey(code, 1, labelFor(code)); }
        });
        return b;
    }

    /** 长按连发：按下立即发一次，之后每 120ms 重发 */
    private void bindRepeat(final View v, final int code) {
        final Runnable[] rep = new Runnable[1];
        rep[0] = new Runnable() {
            @Override public void run() {
                sendKey(code, 1, labelFor(code));
                ui.postDelayed(this, 120);
            }
        };
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View view, MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) {
                    view.setPressed(true);
                    sendKey(code, 1, labelFor(code));
                    ui.postDelayed(rep[0], 420);
                    return true;
                }
                if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                    view.setPressed(false);
                    ui.removeCallbacks(rep[0]);
                    return true;
                }
                return false;
            }
        });
    }

    private static String labelFor(int code) {
        switch (code) {
            case K_UP: return "上";
            case K_DOWN: return "下";
            case K_LEFT: return "左";
            case K_RIGHT: return "右";
            case K_OK: return "OK";
            case K_BACK: return "返回";
            case K_HOME: return "主页";
            case K_MENU: return "菜单";
            case K_VOL_UP: return "音量+";
            case K_VOL_DOWN: return "音量-";
            case K_MUTE: return "静音";
            case K_POWER: return "电源";
            case K_SOURCE: return "信号源";
            case K_VOICE: return "语音";
            case K_SETTINGS: return "设置";
            default: return "按键 " + code;
        }
    }

    private void flash(final String msg, final boolean error) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (status == null) return;
                status.setText(msg);
                status.setTextColor(error ? 0xFFFCA5A5 : 0xFF9DBBFF);
                ui.removeCallbacks(clearStatus);
                ui.postDelayed(clearStatus, 2200);
            }
        });
    }

    private void setStatusIdle() {
        ui.post(new Runnable() {
            @Override public void run() {
                if (status != null) status.setTextColor(0xFF9DBBFF);
            }
        });
    }

    private void sendKey(final int code, final int repeat, final String label) {
        if (ip.isEmpty()) {
            flash("请先在发送页选择投影仪并填写 IP", true);
            return;
        }
        if (pin.length() != 4) {
            flash("缺少 4 位投屏码，无法验证遥控请求", true);
            return;
        }
        pool.execute(new Runnable() {
            @Override public void run() {
                HttpURLConnection conn = null;
                try {
                    String url = "http://" + ip + ":" + port + "/key?code=" + code
                            + "&repeat=" + repeat + "&pin=" + URLEncoder.encode(pin, "UTF-8");
                    conn = (HttpURLConnection) new URL(url).openConnection();
                    conn.setConnectTimeout(1200);
                    conn.setReadTimeout(1800);
                    conn.setRequestMethod("GET");
                    String body = "";
                    if (conn.getResponseCode() == 200) {
                        BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
                        StringBuilder sb = new StringBuilder();
                        String l;
                        while ((l = br.readLine()) != null) sb.append(l);
                        br.close();
                        body = sb.toString();
                    }
                    if (body.contains("\"ok\":true")) {
                        flash("已发送：" + label, false);
                    } else if (body.contains("no_key_inject")) {
                        flash("投影仪未允许按键注入（需 root/已配置 su）", true);
                    } else if (body.contains("bad_pin")) {
                        flash("投屏码不匹配，请在发送页更新投屏码", true);
                    } else if (body.contains("busy")) {
                        flash("投影仪正忙，请稍后再试", true);
                    } else {
                        flash("投影仪未响应遥控请求", true);
                    }
                } catch (Exception e) {
                    flash("无法连接投影仪（" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + "）", true);
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        });
    }

    private void sendFocus() {
        if (ip.isEmpty()) { flash("请先选择投影仪并填写 IP", true); return; }
        flash("正在请求投影仪自动对焦…", false);
        pool.execute(new Runnable() {
            @Override public void run() {
                HttpURLConnection conn = null;
                try {
                    String url = "http://" + ip + ":" + port + "/focus?pin=" + URLEncoder.encode(pin, "UTF-8");
                    conn = (HttpURLConnection) new URL(url).openConnection();
                    conn.setConnectTimeout(1200);
                    conn.setReadTimeout(2500);
                    conn.setRequestMethod("GET");
                    BufferedReader br = new BufferedReader(new InputStreamReader(
                            conn.getResponseCode() == 200 ? conn.getInputStream() : conn.getErrorStream(), "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String l;
                    while (br != null && (l = br.readLine()) != null) sb.append(l);
                    if (br != null) br.close();
                    String body = sb.toString();
                    if (body.contains("\"ok\":true")) flash("已开始自动对焦（约 10–20 秒）", false);
                    else if (body.contains("busy_casting")) flash("投屏中无法自动对焦，请先停止投屏", true);
                    else if (body.contains("no_focus_app")) flash("该投影仪未装自动对焦组件", true);
                    else flash("自动对焦请求失败", true);
                } catch (Exception e) {
                    flash("无法连接投影仪：" + e.getMessage(), true);
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        });
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        try { pool.shutdownNow(); } catch (Throwable ignore) { }
        super.onDestroy();
    }
}
