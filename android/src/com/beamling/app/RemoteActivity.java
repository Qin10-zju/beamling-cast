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
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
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
 * 手机遥控模拟器（v0.11.5）：透明悬浮卡片（初始贴右下、宽度约屏宽 62%），
 * 整张卡片除按钮外任意空白/文字处按住即可拖动（右手单手操作），布局按投影仪实体遥控器复刻（省略语音麦克风）。
 * 按键经接收端 GET /key 注入：音量/静音由接收端直接调 AudioManager（即时），其余经 KeyDaemon 同步注入；
 * 方向/音量按住连发采用单请求循环（不堆积队列）；「投屏界面」调 ProjectorOpener（/show → LAN 8768 LAUNCH）。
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

    /** 长按连发：首按 360ms 后开始连发，单次往返完成后间隔 80ms 再发下一次（不堆积） */
    private static final long REPEAT_START_MS = 360L;
    private static final long REPEAT_INTERVAL_MS = 80L;

    private String ip;
    private String pin;
    private String name;
    private int port = 8767;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private TextView status;
    private LinearLayout card;
    private FrameLayout rootView;
    private int statusBarH, navBarH;
    /** 操作反馈行（如「已发送：音量+」/错误提示），空闲时隐藏不占位；v0.11.8 起不再显示常驻操作说明 */
    private final Runnable clearStatus = new Runnable() {
        @Override public void run() {
            if (status != null) {
                status.setText("");
                status.setVisibility(View.GONE);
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
        statusBarH = systemDimen("status_bar_height", 26);
        navBarH = systemDimen("navigation_bar_height", 48);
        int dp10 = Ui.dp(this, 10);
        // 卡片宽度：屏宽的 62%（≤ 2/3），夹在 196–244dp
        cardW = (int) (screenW * 0.62f);
        cardW = Math.min(cardW, Ui.dp(this, 244));
        cardW = Math.max(cardW, Math.min(Ui.dp(this, 196), screenW - Ui.dp(this, 16)));
        if (cardW > screenW - Ui.dp(this, 16)) cardW = screenW - Ui.dp(this, 16);

        // v0.11.7：透明全屏承托，点卡片以外的任意位置自动收起。
        // 窗口铺满全屏（背景透明）→ 卡片外的点击落到 root 上被它消费并 finish()（模态窗口，不会穿透到下面的发送页）；
        // 卡片仍是 62% 屏宽的悬浮块，初始贴右下角，用 BOTTOM|END + rightMargin/bottomMargin 定位（拖动改这两个 margin）。
        WindowManager.LayoutParams wlp = win.getAttributes();
        wlp.width = WindowManager.LayoutParams.MATCH_PARENT;
        wlp.height = WindowManager.LayoutParams.MATCH_PARENT;
        win.setAttributes(wlp);

        FrameLayout root = new FrameLayout(this);
        root.setClipChildren(false);
        root.setClipToPadding(false);
        rootView = root;
        root.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); } // 点卡片以外的空白 → 收起面板
        });

        card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.gradientV(this, 0xFF262C37, 0xFF11141A, 20, 1.3f, 0xFF3F4859));
        card.setPadding(dp10, Ui.dp(this, 8), dp10, dp10);
        card.setElevation(Ui.dp(this, 8));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(cardW,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.BOTTOM | Gravity.END;
        cardLp.rightMargin = dp10;
        // 原窗口坐标是「距屏幕底」的偏移，root 的底边已在导航栏之上 → 扣掉 navBarH
        cardLp.bottomMargin = Math.max(navBarH + Ui.dp(this, 6), Ui.dp(this, 72)) - navBarH;
        root.addView(card, cardLp);

        // ---- 顶部拖动条 + 关闭（整张卡片空白/文字处都可拖动，按钮区域除外） ----
        LinearLayout header = Ui.row(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout handle = Ui.row(this);
        handle.setGravity(Gravity.CENTER_VERTICAL);
        handle.setPadding(Ui.dp(this, 4), 0, Ui.dp(this, 4), 0);
        TextView grip = Ui.text(this, "⠿", 13, 0xFF7F96BE, Ui.W_BOLD);
        handle.addView(grip);
        TextView title = Ui.text(this, " 遥控器", 11, 0xFF8FB2F5, Ui.W_MED);
        title.setMaxLines(1);
        handle.addView(title);
        header.addView(handle, new LinearLayout.LayoutParams(0, Ui.dp(this, 28), 1f));
        TextView close = Ui.text(this, "✕", 12.5f, 0xFF94A3B8, Ui.W_MED);
        close.setGravity(Gravity.CENTER);
        close.setBackground(Ui.ripple(this, Ui.roundStroke(this, 0x00000000, 14, 0, 0), 14, 0x33FFFFFF));
        close.setClickable(true);
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        header.addView(close, new LinearLayout.LayoutParams(Ui.dp(this, 32), Ui.dp(this, 32)));
        card.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 32)));

        status = Ui.text(this, "", 10.5f, 0xFF8FB2F5, Ui.W_REG);
        status.setMaxLines(2);
        status.setPadding(Ui.dp(this, 4), Ui.dp(this, 2), Ui.dp(this, 4), Ui.dp(this, 2));
        status.setVisibility(View.GONE);
        card.addView(status);

        int innerW = cardW - 2 * dp10;

        // ---- 第 1 行：电源（红）· 装饰麦克风孔 · 信号源 ----
        LinearLayout row1 = Ui.row(this);
        row1.setGravity(Gravity.CENTER_VERTICAL);
        row1.addView(roundKey("电源", K_POWER, false, 44, 11f, 0xFFFF7A7A, true));
        row1.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        View micHole = new View(this);
        micHole.setBackground(Ui.roundStroke(this, 0xFF080A0E, 5, 1f, 0xFF404857));
        row1.addView(micHole, new LinearLayout.LayoutParams(Ui.dp(this, 10), Ui.dp(this, 10)));
        row1.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        row1.addView(roundKey("信号源", K_SOURCE, false, 44, 10.5f, Ui.TEXT, false));
        LinearLayout.LayoutParams r1lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r1lp.topMargin = Ui.dp(this, 4);
        card.addView(row1, r1lp);

        // ---- 第 2 行：自绘圆形方向键 + OK ----
        DpadView dpad = new DpadView(this);
        int dsz = Math.max(Ui.dp(this, 116), Math.min(Ui.dp(this, 168), innerW - Ui.dp(this, 44)));
        LinearLayout.LayoutParams dpLp = new LinearLayout.LayoutParams(dsz, dsz);
        dpLp.gravity = Gravity.CENTER_HORIZONTAL;
        dpLp.topMargin = Ui.dp(this, 5);
        card.addView(dpad, dpLp);

        // ---- 第 3 行：返回 · 空位（省略语音）· 菜单 ----
        LinearLayout row3 = Ui.row(this);
        row3.addView(cell(roundKey("返回", K_BACK, false, 44, 11f, Ui.TEXT, false)), lpWeight1());
        row3.addView(cell(null), lpWeight1());
        row3.addView(cell(roundKey("菜单", K_MENU, false, 44, 11f, Ui.TEXT, false)), lpWeight1());
        LinearLayout.LayoutParams r3lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r3lp.topMargin = Ui.dp(this, 5);
        card.addView(row3, r3lp);

        // ---- 第 4 行：音量摇杆 | 主页 + 静音 | F+ / F- 手动对焦摇杆 ----
        int rockerW = Ui.dp(this, 50), rockerH = Ui.dp(this, 88);
        LinearLayout row4 = Ui.row(this);

        FrameLayout colVol = new FrameLayout(this);
        colVol.addView(rocker("音量+", K_VOL_UP, "音量−", K_VOL_DOWN, 11.5f, 0xFFE8EDF5),
                new FrameLayout.LayoutParams(rockerW, rockerH, Gravity.CENTER));

        LinearLayout colMidInner = new LinearLayout(this);
        colMidInner.setOrientation(LinearLayout.VERTICAL);
        colMidInner.setGravity(Gravity.CENTER_HORIZONTAL);
        colMidInner.addView(roundKey("主页", K_HOME, false, 44, 11f, Ui.TEXT, false));
        TextView mute = roundKey("静音", K_MUTE, false, 38, 10f, Ui.TEXT, false);
        LinearLayout.LayoutParams muteLp = new LinearLayout.LayoutParams(Ui.dp(this, 38), Ui.dp(this, 38));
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

        // ---- 底部扩展：投屏界面 / 对焦 / 设置 ----
        LinearLayout row5 = Ui.row(this);
        TextView showBtn = chip("投屏界面", true);
        showBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                sendShow();
            }
        });
        TextView focusBtn = chip("对焦", false);
        focusBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                sendFocus();
            }
        });
        TextView setBtn = chip("设置", false);
        setBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                sendKey(K_SETTINGS, 1, labelFor(K_SETTINGS));
            }
        });
        LinearLayout.LayoutParams c1 = new LinearLayout.LayoutParams(0, Ui.dp(this, 36), 1.15f);
        LinearLayout.LayoutParams c2 = new LinearLayout.LayoutParams(0, Ui.dp(this, 36), 1f);
        LinearLayout.LayoutParams c3 = new LinearLayout.LayoutParams(0, Ui.dp(this, 36), 1f);
        c2.leftMargin = Ui.dp(this, 4);
        c3.leftMargin = Ui.dp(this, 4);
        row5.addView(showBtn, c1);
        row5.addView(focusBtn, c2);
        row5.addView(setBtn, c3);
        LinearLayout.LayoutParams r5lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r5lp.topMargin = Ui.dp(this, 6);
        card.addView(row5, r5lp);

        // 整张卡片可拖动（按钮/方向键等可点击子视图会优先消费触摸，其余文字与空白处会冒泡到卡片）
        attachDrag(card);

        setContentView(root);
        card.post(new Runnable() {
            @Override public void run() {
                cardH = card.getHeight();
            }
        });
    }

    private int systemDimen(String name, int fallbackDp) {
        try {
            int id = getResources().getIdentifier(name, "dimen", "android");
            if (id > 0) return getResources().getDimensionPixelSize(id);
        } catch (Throwable ignore) { }
        return Ui.dp(this, fallbackDp);
    }

    /**
     * 整卡拖动：按住卡片任意非按钮区域（含标题、提示文字、空白）超过 6dp 即开始拖动；
     * 改卡片在 root 里的 BOTTOM|END margin（距右/距底），夹在全屏 root 的四边安全区内。
     */
    private void attachDrag(final View target) {
        target.setOnTouchListener(new View.OnTouchListener() {
            float downRawX, downRawY;
            int startOffRight, startOffBottom;
            boolean dragging;

            @Override public boolean onTouch(View v, MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) {
                    FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
                    downRawX = e.getRawX();
                    downRawY = e.getRawY();
                    startOffRight = lp.rightMargin;
                    startOffBottom = lp.bottomMargin;
                    dragging = false;
                    return true;
                }
                if (a == MotionEvent.ACTION_MOVE) {
                    float dxF = e.getRawX() - downRawX;
                    float dyF = e.getRawY() - downRawY;
                    if (!dragging) {
                        if (Math.hypot(dxF, dyF) < Ui.dp(RemoteActivity.this, 6)) return true;
                        dragging = true;
                        if (card != null) card.setAlpha(0.9f);
                    }
                    FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
                    int rw = rootView != null && rootView.getWidth() > 0 ? rootView.getWidth() : screenW;
                    int rh = rootView != null && rootView.getHeight() > 0 ? rootView.getHeight() : screenH;
                    int dx = Math.round(dxF);
                    int dy = Math.round(dyF);
                    int safe = Ui.dp(RemoteActivity.this, 6);
                    int maxRight = Math.max(0, rw - cardW);
                    int estH = cardH > 0 ? cardH : Ui.dp(RemoteActivity.this, 460);
                    int maxBottom = Math.max(safe, rh - safe - estH);
                    lp.gravity = Gravity.BOTTOM | Gravity.END;
                    lp.rightMargin = Math.max(0, Math.min(maxRight, startOffRight - dx));
                    lp.bottomMargin = Math.max(safe, Math.min(maxBottom, startOffBottom - dy));
                    card.setLayoutParams(lp);
                    return true;
                }
                if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                    if (dragging) {
                        dragging = false;
                        if (card != null) card.setAlpha(1f);
                        cardH = card.getHeight();
                    }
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
        TextView b = Ui.text(this, label, 11.5f, primary ? 0xFFDCE9FF : 0xFFA9B9D6, Ui.W_MED);
        b.setGravity(Gravity.CENTER);
        Drawable bg = primary
                ? Ui.roundStroke(this, 0xFF223C68, 10, 1f, 0xFF3E67A8)
                : Ui.roundStroke(this, 0xFF1C2330, 10, 1f, 0xFF2C384C);
        b.setBackground(Ui.ripple(this, bg, 10, 0x33FFFFFF));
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
            @Override public void onClick(View v) {
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                sendKey(code, 1, labelFor(code));
            }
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
        b.setBackground(Ui.ripple(this, Ui.round(this, 0x00FFFFFF, 24), 24, 0x33FFFFFF));
        if (code == K_FOCUS_PLUS || code == K_FOCUS_MINUS) bindFocusHold(b, code);
        else bindRepeat(b, code);
        return b;
    }

    /**
     * 通用长按连发（单请求循环）：按下立即发送一次 + 轻震动，360ms 后按 80ms 间隔循环；
     * 每次请求同步返回后才发下一次，避免慢键在队列中堆积导致松手后还在动作。
     */
    private void bindRepeat(final View v, final int code) {
        final boolean[] held = new boolean[1];
        final int[] gen = new int[1];
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View view, MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) {
                    view.setPressed(true);
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    held[0] = true;
                    final int g = ++gen[0];
                    final boolean[] flag = held;
                    pool.execute(new Runnable() {
                        @Override public void run() { repeatLoop(code, labelFor(code), g, gen, flag, 1); }
                    });
                    return true;
                }
                if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                    view.setPressed(false);
                    held[0] = false;
                    gen[0]++;
                    return true;
                }
                return false;
            }
        });
    }

    private void repeatLoop(int code, String label, int myGen, int[] gen, boolean[] held, int startRepeat) {
        boolean first = true;
        long firstEndAt = 0;
        while (held[0] && gen[0] == myGen) {
            long t0 = SystemClock.uptimeMillis();
            boolean ok = keyRequest(code, 1, label, first);
            if (!ok) return;
            first = false;
            long took = SystemClock.uptimeMillis() - t0;
            if (startRepeat > 0 && firstEndAt == 0) {
                firstEndAt = t0 + Math.max(REPEAT_START_MS, took);
            }
            long wait;
            if (firstEndAt > 0 && SystemClock.uptimeMillis() < firstEndAt) {
                wait = firstEndAt - SystemClock.uptimeMillis();
            } else {
                wait = Math.max(0, REPEAT_INTERVAL_MS - took);
            }
            if (wait > 0) {
                try { Thread.sleep(wait); } catch (Exception e) { return; }
            }
        }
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
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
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
            boolean ok = keyRequest(code, 1, labelFor(code), first);
            if (!ok) return;
            first = false;
            try { Thread.sleep(20); } catch (Exception ignore) { return; }
        }
    }

    private static String keyError(String body) {
        if (body.contains("no_key_inject")) return "投影仪未允许按键注入（需 root/已配置 su）";
        if (body.contains("bad_pin")) return "投屏码不匹配，请在发送页更新投屏码";
        if (body.contains("busy")) return "投影仪正忙，请稍后再试";
        return "投影仪未响应遥控请求";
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
                status.setVisibility(View.VISIBLE);
                status.setText(msg);
                status.setTextColor(error ? 0xFFFCA5A5 : 0xFF9DBBFF);
                ui.removeCallbacks(clearStatus);
                ui.postDelayed(clearStatus, 2400);
            }
        });
    }

    /** 同步发送按键请求（在工作线程调用）；返回 true 表示投影仪已接受 */
    private boolean keyRequest(final int code, final int repeat, final String label, final boolean showSent) {
        if (ip.isEmpty()) { flash("请先在发送页选择投影仪并填写 IP", true); return false; }
        if (pin.length() != 4) { flash("缺少 4 位投屏码，无法验证遥控请求", true); return false; }
        HttpURLConnection conn = null;
        try {
            String url = "http://" + ip + ":" + port + "/key?code=" + code
                    + "&repeat=" + repeat + "&pin=" + URLEncoder.encode(pin, "UTF-8");
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(1200);
            conn.setReadTimeout(2200);
            conn.setRequestMethod("GET");
            String body = readBody(conn);
            if (body.contains("\"ok\":true")) {
                if (showSent) flash("已发送：" + label, false);
                return true;
            }
            flash(keyError(body), true);
            return false;
        } catch (Exception e) {
            flash("无法连接投影仪（" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + "）", true);
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void sendKey(final int code, final int repeat, final String label) {
        if (ip.isEmpty()) { flash("请先在发送页选择投影仪并填写 IP", true); return; }
        if (pin.length() != 4) { flash("缺少 4 位投屏码，无法验证遥控请求", true); return; }
        pool.execute(new Runnable() {
            @Override public void run() { keyRequest(code, repeat, label, true); }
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

    /** 圆形方向键 + 中央 OK：自绘、按方位判定、滑动换区、分区高亮、长按连发（单请求循环不堆积） */
    private final class DpadView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arrow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private int active; // 0 无 / 1 上 2 下 3 左 4 右 5 OK
        private int moveGen = 0;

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
            active = r;
            invalidate();
            final int g = ++moveGen;
            int code = codeFor(r);
            if (code > 0) {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                final int codeF = code;
                final boolean continuous = r >= 1 && r <= 4;
                pool.execute(new Runnable() {
                    @Override public void run() {
                        dpadLoop(codeF, g, continuous);
                    }
                });
            }
        }

        private void dpadLoop(int code, int myGen, boolean continuous) {
            boolean first = true;
            long startRepeatAt = 0;
            while (active == regionForCode(code) && moveGen == myGen) {
                long t0 = SystemClock.uptimeMillis();
                boolean ok = keyRequest(code, 1, labelFor(code), first);
                if (!ok) return;
                first = false;
                long took = SystemClock.uptimeMillis() - t0;
                if (!continuous) return;
                if (startRepeatAt == 0) startRepeatAt = t0 + Math.max(REPEAT_START_MS, took);
                long now = SystemClock.uptimeMillis();
                long wait = now < startRepeatAt ? startRepeatAt - now : Math.max(0, REPEAT_INTERVAL_MS - took);
                if (wait > 0) {
                    try { Thread.sleep(wait); } catch (Exception e) { return; }
                }
            }
        }

        private int regionForCode(int code) {
            switch (code) {
                case K_UP: return 1;
                case K_DOWN: return 2;
                case K_LEFT: return 3;
                case K_RIGHT: return 4;
                case K_OK: return 5;
                default: return 0;
            }
        }

        private void release() {
            moveGen++;
            active = 0;
            invalidate();
        }

        @Override protected void onDetachedFromWindow() {
            moveGen++;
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
