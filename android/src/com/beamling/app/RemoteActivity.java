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
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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
 * 手机遥控模拟器（v0.11.1）：按投影仪实体遥控器布局复刻按键，省略语音麦克风。
 * 自上而下：电源 / 信号源 → 圆形方向键 + OK → 返回 / 菜单 → 音量摇杆、主页+静音、F+/F- 手动对焦摇杆。
 * 按键经接收端 HTTP `/key`（root 辅助进程 InputManager 注入）；F+/F-（141/142）由厂商 WindowManager
 * 识别为对焦加减；方向/音量/对焦支持长按连发。实体遥控器没有的「设置 / 自动对焦」收在底部扩展行。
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
                status.setTextColor(0xFF9DBBFF);
                status.setText("点按发送按键 · 方向/音量/对焦可长按连发");
            }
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
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int w = Math.min(screenW, Ui.dp(this, 440));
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
        TextView dev = Ui.text(this, name.isEmpty() ? "投影仪" : name, 12, Ui.SUB, Ui.W_REG);
        dev.setMaxLines(1);
        top.addView(dev);
        content.addView(top);

        String sub = ip + ":" + port + (pin.length() == 4 ? " · 投屏码已验证" : " · 未设置投屏码");
        TextView subTv = Ui.text(this, sub, 11.5f, Ui.MUTED, Ui.W_REG);
        content.addView(subTv, Ui.mt(this, 6));

        status = Ui.text(this, "点按发送按键 · 方向/音量/对焦可长按连发", 12, 0xFF9DBBFF, Ui.W_REG);
        status.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        status.setBackground(Ui.roundStroke(this, 0xCC101725, 12, 1, Ui.STROKE));
        content.addView(status, Ui.mt(this, 10));

        // ---- 遥控器机身（复刻实体遥控器）----
        LinearLayout body = Ui.col(this);
        body.setBackground(Ui.gradientV(this, 0xFF272C35, 0xFF13161B, 36, 1.2f, 0xFF3C4453));
        body.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 18));
        body.setElevation(Ui.dp(this, 4));
        int bodyW = Math.min(w - Ui.dp(this, 24), Ui.dp(this, 318));
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(bodyW, ViewGroup.LayoutParams.WRAP_CONTENT);
        bodyLp.gravity = Gravity.CENTER_HORIZONTAL;
        bodyLp.topMargin = Ui.dp(this, 12);
        content.addView(body, bodyLp);

        // 第 1 行：电源（左）· 麦克风孔（装饰，不可点）· 信号源（右）
        LinearLayout row1 = Ui.row(this);
        row1.setGravity(Gravity.CENTER_VERTICAL);
        row1.addView(roundKey("电源", K_POWER, false, 54, 13f, 0xFFFF7A7A, true));
        row1.addView(new View(this), spacerWeight());
        View micHole = new View(this);
        micHole.setBackground(Ui.roundStroke(this, 0xFF080A0E, 7, 1.2f, 0xFF404857));
        row1.addView(micHole, new LinearLayout.LayoutParams(Ui.dp(this, 14), Ui.dp(this, 14)));
        row1.addView(new View(this), spacerWeight());
        row1.addView(roundKey("信号源", K_SOURCE, false, 54, 12f, Ui.TEXT, false));
        body.addView(row1);

        // 第 2 行：圆形方向键 + 中央 OK
        DpadView dpad = new DpadView(this);
        int dsz = Math.min(bodyW - Ui.dp(this, 84), Ui.dp(this, 224));
        LinearLayout.LayoutParams dpLp = new LinearLayout.LayoutParams(dsz, dsz);
        dpLp.gravity = Gravity.CENTER_HORIZONTAL;
        dpLp.topMargin = Ui.dp(this, 11);
        body.addView(dpad, dpLp);

        // 第 3 行：返回（左）· 空位（原语音麦克风已省略）· 菜单（右）
        LinearLayout row3 = Ui.row(this);
        row3.addView(cell(roundKey("返回", K_BACK, false, 52, 13f, Ui.TEXT, false)), lpWeight1());
        row3.addView(cell(null), lpWeight1());
        row3.addView(cell(roundKey("菜单", K_MENU, false, 52, 13f, Ui.TEXT, false)), lpWeight1());
        LinearLayout.LayoutParams r3lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r3lp.topMargin = Ui.dp(this, 11);
        body.addView(row3, r3lp);

        // 第 4 行：音量摇杆 | 主页 + 静音 | F+ / F- 手动对焦摇杆
        LinearLayout row4 = Ui.row(this);
        LinearLayout volRocker = rocker("音量+", K_VOL_UP, "音量−", K_VOL_DOWN, 14f, 0xFFE8EDF5);
        LinearLayout focusRocker = rocker("F+", K_FOCUS_PLUS, "F−", K_FOCUS_MINUS, 17f, 0xFFE8EDF5);

        FrameLayout colVol = new FrameLayout(this);
        FrameLayout.LayoutParams rockerLp1 = new FrameLayout.LayoutParams(Ui.dp(this, 62), Ui.dp(this, 112), Gravity.CENTER);
        colVol.addView(volRocker, rockerLp1);

        LinearLayout colMidInner = new LinearLayout(this);
        colMidInner.setOrientation(LinearLayout.VERTICAL);
        colMidInner.setGravity(Gravity.CENTER_HORIZONTAL);
        colMidInner.addView(roundKey("主页", K_HOME, false, 56, 13f, Ui.TEXT, false));
        TextView mute = roundKey("静音", K_MUTE, false, 46, 12f, Ui.TEXT, false);
        LinearLayout.LayoutParams muteLp = new LinearLayout.LayoutParams(Ui.dp(this, 46), Ui.dp(this, 46));
        muteLp.topMargin = Ui.dp(this, 9);
        colMidInner.addView(mute, muteLp);
        FrameLayout colMid = new FrameLayout(this);
        colMid.addView(colMidInner, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        FrameLayout colFocus = new FrameLayout(this);
        FrameLayout.LayoutParams rockerLp2 = new FrameLayout.LayoutParams(Ui.dp(this, 62), Ui.dp(this, 112), Gravity.CENTER);
        colFocus.addView(focusRocker, rockerLp2);

        row4.addView(colVol, lpWeight1());
        row4.addView(colMid, lpWeight1());
        row4.addView(colFocus, lpWeight1());
        LinearLayout.LayoutParams r4lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 116));
        r4lp.topMargin = Ui.dp(this, 11);
        body.addView(row4, r4lp);

        // 机身下方说明 + 扩展功能（实体遥控器没有的键收在这里）
        TextView caption = Ui.text(this, "实体遥控器按键复刻 · 已省略语音麦克风", 11, Ui.MUTED, Ui.W_REG);
        caption.setGravity(Gravity.CENTER);
        content.addView(caption, Ui.mt(this, 8));

        LinearLayout ext = Ui.row(this);
        ext.setGravity(Gravity.CENTER);
        TextView settingsChip = chip("设置");
        settingsChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendKey(K_SETTINGS, 1, labelFor(K_SETTINGS)); }
        });
        ext.addView(settingsChip);
        TextView focusChip = chip("自动对焦（约 10–20 秒）");
        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fLp.leftMargin = Ui.dp(this, 10);
        focusChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendFocus(); }
        });
        ext.addView(focusChip, fLp);
        content.addView(ext, Ui.mt(this, 8));

        TextView note = Ui.text(this, "F+ / F− 手动对焦，按住连续调节；自动对焦约 10–20 秒。投影仪关机断网时，网络遥控无法唤醒，需用实体遥控器开机。",
                11, Ui.MUTED, Ui.W_REG);
        note.setGravity(Gravity.CENTER);
        content.addView(note, Ui.mt(this, 10));

        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    private LinearLayout.LayoutParams spacerWeight() {
        return new LinearLayout.LayoutParams(0, 1, 1f);
    }

    private LinearLayout.LayoutParams lpWeight1() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    /** 三列均分的一格：内容居中（v 为 null 时空占位） */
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

    /** 圆角按键（返回/电源/方向等） */
    private TextView compact(String text, int color) {
        TextView b = Ui.text(this, text, 14, color, Ui.W_MED);
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        b.setBackground(Ui.ripple(this, Ui.roundStroke(this, Ui.CARD2, 12, 1, Ui.STROKE), 12, 0x33FFFFFF));
        b.setClickable(true);
        return b;
    }

    private TextView chip(String label) {
        TextView b = Ui.text(this, label, 13, 0xFFA9C2F5, Ui.W_MED);
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(this, 14), Ui.dp(this, 9), Ui.dp(this, 14), Ui.dp(this, 9));
        b.setBackground(Ui.ripple(this, Ui.roundStroke(this, Ui.CARD2, 12, 1, Ui.STROKE), 12, 0x33FFFFFF));
        b.setClickable(true);
        return b;
    }

    /** 遥控器机身圆形按键：深色渐变 + 细描边 + 涟漪；电源键为红色调；repeatable 支持长按连发 */
    private TextView roundKey(String label, final int code, boolean repeatable, int sizeDp,
                              float textSp, int textColor, boolean danger) {
        TextView b = Ui.text(this, label, textSp, textColor, Ui.W_MED);
        b.setGravity(Gravity.CENTER);
        float r = sizeDp / 2f;
        android.graphics.drawable.GradientDrawable normal = danger
                ? Ui.gradientV(this, 0xFF3A2026, 0xFF231418, r, 1.1f, 0xFF6B3340)
                : Ui.gradientV(this, 0xFF333A46, 0xFF20242C, r, 1.1f, 0xFF4A5364);
        b.setBackground(Ui.ripple(this, normal, r, 0x33FFFFFF));
        b.setClickable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Ui.dp(this, sizeDp), Ui.dp(this, sizeDp));
        b.setLayoutParams(lp);
        if (repeatable) {
            bindRepeat(b, code);
        } else {
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { sendKey(code, 1, labelFor(code)); }
            });
        }
        return b;
    }

    /** 竖向胶囊摇杆（音量键 / F+ F- 对焦键）：一个胶囊里上下两个长按连发按键 */
    private LinearLayout rocker(String topLabel, int topCode, String botLabel, int botCode, float sp, int color) {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.VERTICAL);
        pill.setBackground(Ui.gradientV(this, 0xFF2F3541, 0xFF1B1F26, 32, 1.1f, 0xFF454E5F));
        int p = Ui.dp(this, 4);
        pill.setPadding(p, p, p, p);
        TextView up = rockerKey(topLabel, topCode, sp, color);
        TextView down = rockerKey(botLabel, botCode, sp, color);
        pill.addView(up, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        View gap = new View(this);
        pill.addView(gap, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 2)));
        pill.addView(down, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return pill;
    }

    private TextView rockerKey(String label, final int code, float sp, int color) {
        TextView b = Ui.text(this, label, sp, color, Ui.W_MED);
        b.setGravity(Gravity.CENTER);
        b.setClickable(true);
        b.setBackground(Ui.ripple(this, Ui.round(this, 0x00FFFFFF, 28), 28, 0x33FFFFFF));
        bindRepeat(b, code);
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
                ui.postDelayed(clearStatus, 2200);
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

    /** 圆形方向键 + 中央 OK：自绘，按方位判定按键，方向支持长按连发与分区高亮 */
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

            // 圆盘底
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(0xFF1C2028);
            canvas.drawCircle(cx, cy, R, fill);
            line.setStrokeWidth(Ui.dp(getContext(), 1.4f));
            line.setColor(0xFF3F4757);
            canvas.drawCircle(cx, cy, R - Ui.dp(getContext(), 1), line);

            // 按压分区高亮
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

            // 内圈刻线
            line.setStrokeWidth(Ui.dp(getContext(), 1.0f));
            line.setColor(0xFF2F3644);
            canvas.drawCircle(cx, cy, R * 0.60f, line);

            // 四向箭头
            for (int dir = 1; dir <= 4; dir++) {
                int col = (active == dir) ? 0xFF9DC0FF : 0xFFAAB7CC;
                drawArrow(canvas, cx, cy, R, dir, col);
            }

            // 中央 OK
            float rC = R * 0.335f;
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(active == 5 ? 0xFF35518C : 0xFF2A303B);
            canvas.drawCircle(cx, cy, rC, fill);
            line.setStrokeWidth(Ui.dp(getContext(), 1.4f));
            line.setColor(active == 5 ? 0xFF7CA9FF : 0xFF485163);
            canvas.drawCircle(cx, cy, rC, line);
            text.setColor(0xFFF1F5FB);
            text.setTextSize(Ui.dp(getContext(), 15));
            float base = cy - (text.ascent() + text.descent()) / 2f;
            canvas.drawText("OK", cx, base, text);
        }
    }
}
