package com.beamling.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 手机遥控模拟器（v0.11.2）：透明悬浮卡片（初始贴右下、宽度约屏宽 62%），按住顶部手柄可拖动，
 * 方便右手单手操作；布局按投影仪实体遥控器复刻（省略语音麦克风），底部带「回投屏 / 对焦 / 设置」。
 * 按键经接收端 GET /key 注入（KeyDaemon 同步注入）；「回投屏」调 GET /show 把后台的投影仪 Beamling 拉回前台。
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
    /** 实体遥控器 F+ / F-（厂商 keylayout：F11/F12 → WindowManager 发 action.eostek.adjtfocus 驱动对焦电机） */
    private static final int K_FOCUS_PLUS = 141;
    private static final int K_FOCUS_MINUS = 142;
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
            if (status != null) {
                status.setTextColor(0xFF8FB2F5);
                status.setText("点按发送 · 方向/音量/对焦按住连发");
            }
        }
    };

    private int screenW, screenH, cardW, cardH;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window win = getWindow();
        win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);

        Intent it = getIntent();
        ip = it != null ? it.getStringExtra(EXTRA_IP) : null;
        pin = it != null ? it.getStringExtra(EXTRA_PIN) : null;
        name = it != null ? it.getStringExtra(EXTRA_NAME) : null;
        port = it != null ? it.getIntExtra(EXTRA_PORT, 8767) : 8767;
        if (ip == null) ip = "";
        if (pin == null) pin = "";
        if (name == null) name = "";

        DisplayMetrics dm = new DisplayMetrics();
        win.getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        screenW = dm.widthPixels;
        screenH = dm.heightPixels;
        int dp10 = Ui.dp(this, 10);
        // 卡片宽度：屏宽的 62%（≤ 2/3），夹在 196–244dp
        cardW = (int) (screenW * 0.62f);
        cardW = Math.min(cardW, Ui.dp(this, 244));
        cardW = Math.max(cardW, Math.min(Ui.dp(this, 196), screenW - Ui.dp(this, 16)));
        if (cardW > screenW - Ui.dp(this, 16)) cardW = screenW - Ui.dp(this, 16);

        // 透明悬浮窗：初始贴右下角（上方留出导航栏空间）；拖动时仍用 BOTTOM|END 的 x(距右)/y(距底) 偏移
        WindowManager.LayoutParams wlp = win.getAttributes();
        wlp.width = cardW;
        wlp.height = WindowManager.LayoutParams.WRAP_CONTENT;
        wlp.gravity = Gravity.BOTTOM | Gravity.END;
        wlp.x = dp10;
        wlp.y = Ui.dp(this, 72);
        win.setAttributes(wlp);

        FrameLayout root = new FrameLayout(this);
        root.setClipChildren(false);
        root.setClipToPadding(false);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.gradientV(this, 0xFF262C37, 0xFF11141A, 20, 1.3f, 0xFF3F4859));
        card.setPadding(dp10, Ui.dp(this, 8), dp10, dp10);
        card.setElevation(Ui.dp(this, 8));
        root.addView(card, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- 顶部拖动条 + 关闭 ----
        LinearLayout header = Ui.row(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout handle = Ui.row(this);
        handle.setGravity(Gravity.CENTER_VERTICAL);
        handle.setPadding(Ui.dp(this, 4), 0, Ui.dp(this, 4), 0);
        TextView grip = Ui.text(this, "⠿", 13, 0xFF7F96BE, Ui.W_BOLD);
        handle.addView(grip);
        TextView title = Ui.text(this, " 遥控器 · 按住拖动", 11, 0xFF8FB2F5, Ui.W_MED);
        title.setMaxLines(1);
        handle.addView(title);
        header.addView(handle, new LinearLayout.LayoutParams(0, Ui.dp(this, 26), 1f));
        attachDrag(handle);
        TextView close = Ui.text(this, "✕", 12, 0xFF94A3B8, Ui.W_MED);
        close.setGravity(Gravity.CENTER);
        close.setBackground(Ui.ripple(this, Ui.roundStroke(this, 0x00000000, 13, 0, 0), 13, 0x33FFFFFF));
        close.setClickable(true);
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        header.addView(close, new LinearLayout.LayoutParams(Ui.dp(this, 26), Ui.dp(this, 26)));
        card.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 26)));

        status = Ui.text(this, "点按发送 · 方向/音量/对焦按住连发", 10.5f, 0xFF8FB2F5, Ui.W_REG);
        status.setMaxLines(2);
        status.setPadding(Ui.dp(this, 4), Ui.dp(this, 2), Ui.dp(this, 4), Ui.dp(this, 2));
        card.addView(status);

        int innerW = cardW - 2 * dp10;

        // ---- 第 1 行：电源（红）· 装饰麦克风孔 · 信号源 ----
        LinearLayout row1 = Ui.row(this);
        row1.setGravity(Gravity.CENTER_VERTICAL);
        row1.addView(roundKey("电源", K_POWER, false, 42, 11f, 0xFFFF7A7A, true));
        row1.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        View micHole = new View(this);
        micHole.setBackground(Ui.roundStroke(this, 0xFF080A0E, 5, 1f, 0xFF404857));
        row1.addView(micHole, new LinearLayout.LayoutParams(Ui.dp(this, 10), Ui.dp(this, 10)));
        row1.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        row1.addView(roundKey("信号源", K_SOURCE, false, 42, 10.5f, Ui.TEXT, false));
        LinearLayout.LayoutParams r1lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r1lp.topMargin = Ui.dp(this, 4);
        card.addView(row1, r1lp);

        // ---- 第 2 行：自绘圆形方向键 + OK ----
        DpadView dpad = new DpadView(this);
        int dsz = Math.max(Ui.dp(this, 116), innerW - Ui.dp(this, 48));
        LinearLayout.LayoutParams dpLp = new LinearLayout.LayoutParams(dsz, dsz);
        dpLp.gravity = Gravity.CENTER_HORIZONTAL;
        dpLp.topMargin = Ui.dp(this, 5);
        card.addView(dpad, dpLp);

        // ---- 第 3 行：返回 · 空位（省略语音）· 菜单 ----
        LinearLayout row3 = Ui.row(this);
        row3.addView(cell(roundKey("返回", K_BACK, false, 40, 11f, Ui.TEXT, false)), lpWeight1());
        row3.addView(cell(null), lpWeight1());
        row3.addView(cell(roundKey("菜单", K_MENU, false, 40, 11f, Ui.TEXT, false)), lpWeight1());
        LinearLayout.LayoutParams r3lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r3lp.topMargin = Ui.dp(this, 5);
        card.addView(row3, r3lp);

        // ---- 第 4 行：音量摇杆 | 主页 + 静音 | F+ / F- 手动对焦摇杆 ----
        int rockerW = Ui.dp(this, 50), rockerH = Ui.dp(this, 84);
        LinearLayout row4 = Ui.row(this);

        FrameLayout colVol = new FrameLayout(this);
        colVol.addView(rocker("音量+", K_VOL_UP, "音量−", K_VOL_DOWN, 11.5f, 0xFFE8EDF5),
                new FrameLayout.LayoutParams(rockerW, rockerH, Gravity.CENTER));

        LinearLayout colMidInner = new LinearLayout(this);
        colMidInner.setOrientation(LinearLayout.VERTICAL);
        colMidInner.setGravity(Gravity.CENTER_HORIZONTAL);
        colMidInner.addView(roundKey("主页", K_HOME, false, 44, 11f, Ui.TEXT, false));
        TextView mute = roundKey("静音", K_MUTE, false, 36, 10f, Ui.TEXT, false);
        LinearLayout.LayoutParams muteLp = new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36));
        muteLp.topMargin = Ui.dp(this, 6);
        colMidInner.addView(mute, muteLp);
        FrameLayout colMid = new FrameLayout(this);
        colMid.addView(colMidInner, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        FrameLayout colFocus = new FrameLayout(this);
        colFocus.addView(rocker("F+", K_FOCUS_PLUS, "F−", K_FOCUS_MINUS, 13.5f, 0xFFE8EDF5),
                new FrameLayout.LayoutParams(rockerW, rockerH, Gravity.CENTER));

        row4.addView(colVol, lpWeight1());
        row4.addView(colMid, lpWeight1());
        row4.addView(colFocus, lpWeight1());
        LinearLayout.LayoutParams r4lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, rockerH);
        r4lp.topMargin = Ui.dp(this, 5);
        card.addView(row4, r4lp);

        // ---- 底部扩展：回投屏 / 对焦 / 设置 ----
        LinearLayout row5 = Ui.row(this);
        TextView showBtn = chip("投屏界面", true);
        showBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendShow(); }
        });
        TextView focusBtn = chip("对焦", false);
        focusBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendFocus(); }
        });
        TextView setBtn = chip("设置", false);
        setBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendKey(K_SETTINGS, 1, labelFor(K_SETTINGS)); }
        });
        LinearLayout.LayoutParams c1 = new LinearLayout.LayoutParams(0, Ui.dp(this, 30), 1.15f);
        LinearLayout.LayoutParams c2 = new LinearLayout.LayoutParams(0, Ui.dp(this, 30), 1f);
        LinearLayout.LayoutParams c3 = new LinearLayout.LayoutParams(0, Ui.dp(this, 30), 1f);
        c2.leftMargin = Ui.dp(this, 4);
        c3.leftMargin = Ui.dp(this, 4);
        row5.addView(showBtn, c1);
        row5.addView(focusBtn, c2);
        row5.addView(setBtn, c3);
        LinearLayout.LayoutParams r5lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r5lp.topMargin = Ui.dp(this, 6);
        card.addView(row5, r5lp);

        setContentView(root);
        card.post(new Runnable() {
            @Override public void run() {
                cardH = card.getHeight();
            }
        });
    }

    /** 按住顶部手柄拖动卡片：基于 BOTTOM|END 的 x(距右)/y(距底) 偏移，夹在屏幕范围内 */
    private void attachDrag(final View handle) {
        handle.setOnTouchListener(new View.OnTouchListener() {
            float downRawX, downRawY;
            int startOffRight, startOffBottom;
            boolean dragging;

            @Override public boolean onTouch(View v, MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) {
                    WindowManager.LayoutParams lp = getWindow().getAttributes();
                    downRawX = e.getRawX();
                    downRawY = e.getRawY();
                    startOffRight = lp.x;
                    startOffBottom = lp.y;
                    dragging = true;
                    v.setAlpha(0.6f);
                    return true;
                }
                if (a == MotionEvent.ACTION_MOVE) {
                    if (!dragging) return true;
                    WindowManager.LayoutParams lp = getWindow().getAttributes();
                    int dx = Math.round(e.getRawX() - downRawX);
                    int dy = Math.round(e.getRawY() - downRawY);
                    int maxRight = Math.max(0, screenW - cardW);
                    int maxBottom = Math.max(0, screenH - (cardH > 0 ? cardH : Ui.dp(RemoteActivity.this, 380)));
                    lp.gravity = Gravity.BOTTOM | Gravity.END;
                    lp.x = Math.max(0, Math.min(maxRight, startOffRight - dx));
                    lp.y = Math.max(0, Math.min(maxBottom, startOffBottom - dy));
                    getWindow().setAttributes(lp);
                    return true;
                }
                if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                    dragging = false;
                    v.setAlpha(1f);
                    return true;
                }
                return false;
            }
        });
    }

    private LinearLayout.LayoutParams lpWeight1() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    private FrameLayout cell(View v) {
        FrameLayout f = new FrameLayout(this);
        if (v != null) {
            ViewGroup.LayoutParams vlp = v.getLayoutParams();
            int cw = vlp != null ? vlp.width : ViewGroup.LayoutParams.WRAP_CONTENT;
            int ch = vlp != null ? vlp.height : ViewGroup.LayoutParams.WRAP_CONTENT;
            f.addView(v, new FrameLayout.LayoutParams(cw, ch, Gravity.CENTER));
        }
        return f;
    }

    private TextView chip(String label, boolean primary) {
        TextView b = Ui.text(this, label, 11f, primary ? 0xFFDCE9FF : 0xFFA9B9D6, Ui.W_MED);
        b.setGravity(Gravity.CENTER);
        Drawable bg = primary
                ? Ui.roundStroke(this, 0xFF223C68, 9, 1f, 0xFF3E67A8)
                : Ui.roundStroke(this, 0xFF1C2330, 9, 1f, 0xFF2C384C);
        b.setBackground(Ui.ripple(this, bg, 9, 0x33FFFFFF));
        b.setClickable(true);
        return b;
    }

    private TextView roundKey(String label, final int code, boolean repeatable, int sizeDp,
                              float textSp, int textColor, boolean danger) {
        TextView b = Ui.text(this, label, textSp, textColor, Ui.W_MED);
        b.setGravity(Gravity.CENTER);
        float r = sizeDp / 2f;
        android.graphics.drawable.GradientDrawable normal = danger
                ? Ui.gradientV(this, 0xFF3E2228, 0xFF241419, r, 1.1f, 0xFF6B3340)
                : Ui.gradientV(this, 0xFF343B48, 0xFF1F232B, r, 1.1f, 0xFF4A5364);
        b.setBackground(Ui.ripple(this, normal, r, 0x33FFFFFF));
        b.setClickable(true);
        b.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(this, sizeDp), Ui.dp(this, sizeDp)));
        if (repeatable) bindRepeat(b, code);
        else b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendKey(code, 1, labelFor(code)); }
        });
        return b;
    }

    private LinearLayout rocker(String topLabel, int topCode, String botLabel, int botCode, float sp, int color) {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.VERTICAL);
        pill.setBackground(Ui.gradientV(this, 0xFF303642, 0xFF1A1E25, 25, 1.1f, 0xFF454E5F));
        int p = Ui.dp(this, 3);
        pill.setPadding(p, p, p, p);
        pill.addView(rockerKey(topLabel, topCode, sp, color),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        pill.addView(new View(this), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        pill.addView(rockerKey(botLabel, botCode, sp, color),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return pill;
    }

    private TextView rockerKey(String label, final int code, float sp, int color) {
        TextView b = Ui.text(this, label, sp, color, Ui.W_MED);
        b.setGravity(Gravity.CENTER);
        b.setClickable(true);
        b.setBackground(Ui.ripple(this, Ui.round(this, 0x00FFFFFF, 22), 22, 0x33FFFFFF));
        if (code == K_FOCUS_PLUS || code == K_FOCUS_MINUS) bindFocusHold(b, code);
        else bindRepeat(b, code);
        return b;
    }

    /**
     * F+ / F− 手动对焦：按住时循环发送「按下并保持约 200ms」的物理按键脉冲（详见 KeyDaemon 141/142 分支）。
     * 每次脉冲让投影仪写 sys.lzn.motor.action 多次并显示对焦参照图（厂商服务 100ms 轮询，短按 16ms 看不到参照图）。
     */
    private void bindFocusHold(final View v, final int code) {
        final boolean[] held = new boolean[1];
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View view, MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) {
                    view.setPressed(true);
                    if (!held[0]) {
                        held[0] = true;
                        final boolean[] flag = held;
                        pool.execute(new Runnable() {
                            @Override public void run() { focusHoldLoop(code, flag); }
                        });
                    }
                    return true;
                }
                if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                    view.setPressed(false);
                    held[0] = false;
                    return true;
                }
                return false;
            }
        });
    }

    private void focusHoldLoop(int code, boolean[] held) {
        if (ip.isEmpty()) { flash("请先选择投影仪并填写 IP", true); return; }
        if (pin.length() != 4) { flash("缺少 4 位投屏码，无法验证遥控请求", true); return; }
        boolean first = true;
        while (held[0]) {
            HttpURLConnection conn = null;
            try {
                String url = "http://" + ip + ":" + port + "/key?code=" + code
                        + "&repeat=1&pin=" + URLEncoder.encode(pin, "UTF-8");
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(1200);
                conn.setReadTimeout(2600);
                conn.setRequestMethod("GET");
                String body = readBody(conn);
                if (!body.contains("\"ok\":true")) {
                    flash(keyError(body), true);
                    return;
                }
                if (first) {
                    flash("已发送：" + labelFor(code), false);
                    first = false;
                }
            } catch (Exception e) {
                flash("无法连接投影仪（" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + "）", true);
                return;
            } finally {
                if (conn != null) conn.disconnect();
            }
            try { Thread.sleep(30); } catch (Exception ignore) { return; }
        }
    }

    private static String keyError(String body) {
        if (body.contains("no_key_inject")) return "投影仪未允许按键注入（需 root/已配置 su）";
        if (body.contains("bad_pin")) return "投屏码不匹配，请在发送页更新投屏码";
        if (body.contains("busy")) return "投影仪正忙，请稍后再试";
        return "投影仪未响应遥控请求";
    }

    /** 长按连发：按下立即发一次，420ms 后每 120ms 重发 */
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
            case K_FOCUS_PLUS: return "F+ 手动对焦";
            case K_FOCUS_MINUS: return "F- 手动对焦";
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
                ui.postDelayed(clearStatus, 2400);
            }
        });
    }

    private void sendKey(final int code, final int repeat, final String label) {
        if (ip.isEmpty()) { flash("请先在发送页选择投影仪并填写 IP", true); return; }
        if (pin.length() != 4) { flash("缺少 4 位投屏码，无法验证遥控请求", true); return; }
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
                    String body = readBody(conn);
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

    private static String readBody(HttpURLConnection conn) throws Exception {
        StringBuilder sb = new StringBuilder();
        if (conn.getResponseCode() == 200) {
            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
            String l;
            while ((l = br.readLine()) != null) sb.append(l);
            br.close();
        }
        return sb.toString();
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
                    String body = readBody(conn);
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

    /** 一键回到/启动投屏画面：Beamling 在后台则切回前台（投屏不中断）；没启动则由辅助进程拉起接收界面 */
    private void sendShow() {
        if (ip.isEmpty()) { flash("请先选择投影仪并填写 IP", true); return; }
        flash("正在打开投影仪 Beamling 画面…", false);
        pool.execute(new Runnable() {
            @Override public void run() {
                String r;
                try {
                    r = ProjectorOpener.open(ip, port, pin);
                } catch (Throwable t) {
                    r = ProjectorOpener.UNREACHABLE;
                }
                flash(ProjectorOpener.friendly(r), !ProjectorOpener.isOk(r));
            }
        });
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        try { pool.shutdownNow(); } catch (Throwable ignore) { }
        super.onDestroy();
    }

    /** 圆形方向键 + 中央 OK：自绘、按方位判定、滑动换区、分区高亮、长按连发 */
    private final class DpadView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arrow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private int active; // 0 无 / 1 上 2 下 3 左 4 右 5 OK
        private final Runnable repeat = new Runnable() {
            @Override public void run() {
                if (active >= 1 && active <= 4) {
                    int code = codeFor(active);
                    if (code > 0) sendKey(code, 1, labelFor(code));
                    postDelayed(this, 120);
                }
            }
        };

        DpadView(Context c) {
            super(c);
            line.setStyle(Paint.Style.STROKE);
            text.setTextAlign(Paint.Align.CENTER);
            text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            setClickable(true);
        }

        private int codeFor(int region) {
            switch (region) {
                case 1: return K_UP;
                case 2: return K_DOWN;
                case 3: return K_LEFT;
                case 4: return K_RIGHT;
                case 5: return K_OK;
                default: return -1;
            }
        }

        private int regionAt(float x, float y) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float R = Math.min(cx, cy) - Ui.dp(getContext(), 2);
            float dx = x - cx, dy = y - cy;
            float d = (float) Math.hypot(dx, dy);
            if (d <= R * 0.40f) return 5;
            if (d > R * 1.04f) return 0;
            if (Math.abs(dy) >= Math.abs(dx)) return dy < 0 ? 1 : 2;
            return dx < 0 ? 3 : 4;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                press(regionAt(e.getX(), e.getY()));
                return true;
            }
            if (a == MotionEvent.ACTION_MOVE) {
                int r = regionAt(e.getX(), e.getY());
                if (r != active) press(r);
                return true;
            }
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                release();
                return true;
            }
            return super.onTouchEvent(e);
        }

        private void press(int r) {
            removeCallbacks(repeat);
            active = r;
            invalidate();
            int code = codeFor(r);
            if (code > 0) {
                sendKey(code, 1, labelFor(code));
                if (r >= 1 && r <= 4) postDelayed(repeat, 420);
            }
        }

        private void release() {
            removeCallbacks(repeat);
            active = 0;
            invalidate();
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(repeat);
            super.onDetachedFromWindow();
        }

        private void drawArrow(Canvas c, float cx, float cy, float R, int dir, int color) {
            arrow.setColor(color);
            float t = R * 0.70f;
            float s = R * 0.085f;
            float h = R * 0.10f;
            path.reset();
            switch (dir) {
                case 1:
                    path.moveTo(cx, cy - t - h);
                    path.lineTo(cx - s, cy - t + h * 0.55f);
                    path.lineTo(cx + s, cy - t + h * 0.55f);
                    break;
                case 2:
                    path.moveTo(cx, cy + t + h);
                    path.lineTo(cx - s, cy + t - h * 0.55f);
                    path.lineTo(cx + s, cy + t - h * 0.55f);
                    break;
                case 3:
                    path.moveTo(cx - t - h, cy);
                    path.lineTo(cx - t + h * 0.55f, cy - s);
                    path.lineTo(cx - t + h * 0.55f, cy + s);
                    break;
                default:
                    path.moveTo(cx + t + h, cy);
                    path.lineTo(cx + t - h * 0.55f, cy - s);
                    path.lineTo(cx + t - h * 0.55f, cy + s);
                    break;
            }
            path.close();
            c.drawPath(path, arrow);
        }

        @Override protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float pad = Ui.dp(getContext(), 2);
            float R = Math.min(cx, cy) - pad;

            fill.setStyle(Paint.Style.FILL);
            fill.setColor(0xFF1C2028);
            canvas.drawCircle(cx, cy, R, fill);
            line.setStrokeWidth(Ui.dp(getContext(), 1.2f));
            line.setColor(0xFF3F4757);
            canvas.drawCircle(cx, cy, R - Ui.dp(getContext(), 1), line);

            if (active >= 1 && active <= 4) {
                float inset = Ui.dp(getContext(), 3);
                RectF oval = new RectF(cx - R + inset, cy - R + inset, cx + R - inset, cy + R - inset);
                float start;
                switch (active) {
                    case 1: start = 225f; break;
                    case 2: start = 45f; break;
                    case 3: start = 135f; break;
                    default: start = -45f; break;
                }
                fill.setColor(0x384C8DFF);
                canvas.drawArc(oval, start, 90f, true, fill);
            }

            line.setStrokeWidth(Ui.dp(getContext(), 0.9f));
            line.setColor(0xFF2F3644);
            canvas.drawCircle(cx, cy, R * 0.60f, line);

            for (int dir = 1; dir <= 4; dir++) {
                int col = (active == dir) ? 0xFF9DC0FF : 0xFFAAB7CC;
                drawArrow(canvas, cx, cy, R, dir, col);
            }

            float rC = R * 0.335f;
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(active == 5 ? 0xFF35518C : 0xFF2A303B);
            canvas.drawCircle(cx, cy, rC, fill);
            line.setStrokeWidth(Ui.dp(getContext(), 1.2f));
            line.setColor(active == 5 ? 0xFF7CA9FF : 0xFF485163);
            canvas.drawCircle(cx, cy, rC, line);
            text.setColor(0xFFF1F5FB);
            text.setTextSize(Ui.dp(getContext(), 10.5f));
            float base = cy - (text.ascent() + text.descent()) / 2f;
            canvas.drawText("OK", cx, base, text);
        }
    }
}
