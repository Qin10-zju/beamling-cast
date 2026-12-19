package com.beamling.app;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 手机发送端（v0.9.1 界面）：
 *  准备态：品牌头 → 投影仪发现/选择（探测+旧广播兼容）→ 4 格投屏码 → 三档画质卡片 → 大按钮 → 投影仪电源卡（待机/唤醒，HTTP 8767）
 *  投屏态：脉冲状态 + 大计时 + 2×2 指标卡（画面/码率/声音/延迟）+ 链路健康 + 静音/最小化/停止
 *  状态机：connecting（1.2s 宽限）→ connected → error/idle，杜绝“开始瞬间闪回已结束”
 */
public class SenderActivity extends Activity {
    private static final int REQ_PROJECTION = 100;
    private static final int REQ_AUDIO = 101;
    private static final int REQ_NOTIF = 102;
    private static final int REQ_SCAN = 103;
    private static final int REQ_CAMERA = 104;
    /** v0.13.0：启动时申请通知权限（用于后台快捷卡片），与 startCast 的 REQ_NOTIF 流程分开 */
    private static final int REQ_NOTIF_CARD = 105;
    static final int DISCOVERY_PORT = 8766;

    private static final String[] Q_NAMES = {"流畅", "标准", "超清"};
    private static final String[] Q_SHORT = {"720p · 4 Mbps", "1080p · 9 Mbps", "1080p · 14 Mbps"};
    private static final String[] Q_SEG = {"720p · 4M", "1080p · 9M", "1080p · 14M"};
    private static final String[] Q_TAG = {"最跟手 · 省流量", "推荐 · 清晰均衡", "极清 · 需好 WiFi"};
    private static final String[] Q_DESC = {
            "720p · 约 4 Mbps · 接收缓冲 2 帧（最低延迟，鼠标/滑动最跟手）",
            "1080p · 约 9 Mbps · 接收缓冲 6 帧（抗抖动，推荐日常使用）",
            "1080p · 约 14 Mbps · 接收缓冲 6 帧（对 WiFi 要求高，适合文字/视频）"
    };

    static final class Device {
        final String ip, name;
        final int port;
        Device(String ip, String name, int port) { this.ip = ip; this.name = name; this.port = port; }
    }

    private SharedPreferences prefs;
    private int quality = 1;
    private String preferredIp = "";
    private String lastPin = "";

    // ---- 准备态 ----
    private LinearLayout setupGroup, manualRow;
    private LinearLayout deviceList;
    private TextView searchBtn, scanBtn, deviceStatus, manualToggle, qualityNote, startBtn, updateBtn;
    private TextView powerSleepBtn, powerWakeBtn, focusBtn, launchBtn;
    private volatile boolean powerBusy = false;
    private TextView recvVerText, upgradeBtn;
    private volatile boolean installBusy = false;
    private EditText ipEdit;
    private PinView pinView;
    private LinearLayout banner;
    private TextView bannerText;
    private final LinearLayout[] qCards = new LinearLayout[3];
    private final TextView[] qTitle = new TextView[3];
    private final TextView[] qL1 = new TextView[3];

    // ---- 投屏态 ----
    private LinearLayout castGroup;
    private TextView castState, castMode, castDevice, castTimer, castLink, muteBtn, minimizeBtn, stopBtn;
    private FrameLayout stopWrap;
    private final TextView[] castQ = new TextView[3];
    private LinearLayout castQRow;
    private View stopFill;
    private ValueAnimator stopAnim;
    private int probeSeq = 0;
    private TextView statBitrate, statAudio, statLatency;
    private final TextView[] statLabels = new TextView[4];
    private final TextView[] statVals = new TextView[4];
    private View castDot, linkDot;
    private ObjectAnimator castPulse;

    // ---- 发现 ----
    private final Map<String, Device> devices = new LinkedHashMap<String, Device>();
    private volatile boolean discovering = false;
    private int discoverySession = 0;

    private boolean requesting = false;
    private boolean castingUi = false;
    private long uiStartAt = 0L;
    private boolean askedNotif = false, askedAudio = false;
    private boolean audioDenied = false;
    private boolean updateBusy = false, pendingUpdate = false;
    /** v0.13.0：跳转到 App 内其它页面（扫码/切换角色）时 onStop 不算「退到后台」，不显示快捷卡片；回到本页 onStart 清掉 */
    private boolean suppressIdleCard = false;
    private Handler handler = new Handler(Looper.getMainLooper());
    /** v0.13.0：发送页是否可见（onStart/onStop 维护）；CastService 停止时据此决定是否补发后台快捷卡片 */
    static volatile boolean uiVisible = false;
    private ScrollView scroll;
    private LinearLayout headerTitle;
    private TextView remoteFab;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        getWindow().setNavigationBarColor(Ui.BG);

        prefs = getSharedPreferences("beamling", MODE_PRIVATE);
        quality = prefs.getInt("quality", 1);
        if (quality < 0 || quality > 2) quality = 1;
        preferredIp = prefs.getString("last_ip", "");
        lastPin = prefs.getString("last_pin", "");

        FrameLayout root = new FrameLayout(this);
        root.addView(new BackdropView(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        scroll = new ScrollView(this);
        // 不用 fillViewport：内容比视口短时若被强行拉成 EXACT 视口高度，Android 16/HyperOS 4 会把首个子项
        // （品牌行）量成全部可用高度、其后标题/投屏仪表盘全变 0 高度，表现为只剩顶部「检查更新」。
        scroll.setFillViewport(false);
        scroll.setBackgroundColor(Color.TRANSPARENT);

        // 宽屏（横屏手机 / 平板 / 电视）居中限宽，避免卡片与按钮被拉得又宽又空
        LinearLayout content = Ui.col(this);
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int contentW = Math.min(screenW, Ui.dp(this, 560));
        content.setPadding(Ui.dp(this, 20), Ui.dp(this, 22), Ui.dp(this, 20), Ui.dp(this, 36));
        content.setGravity(Gravity.TOP);

        buildHeader(content);
        banner = Ui.row(this);
        banner.setGravity(Gravity.CENTER_VERTICAL);
        bannerText = Ui.text(this, "", 13, Ui.TEXT, Ui.W_REG);
        banner.addView(bannerText);
        banner.setVisibility(View.GONE);
        banner.setClickable(true);
        banner.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { hideBanner(); }
        });
        content.addView(banner, Ui.mt(this, 16));

        buildSetup(content);
        buildCast(content);

        scroll.addView(content, new FrameLayout.LayoutParams(contentW, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        buildRemoteFab(root);
        setContentView(root);

        refreshQualityUi();
        if (preferredIp != null && !preferredIp.isEmpty()) probeReceiverVersion(preferredIp);
        castPulse = ObjectAnimator.ofFloat(castDot, "alpha", 1f, 0.25f);
        castPulse.setDuration(850);
        castPulse.setRepeatMode(ValueAnimator.REVERSE);
        castPulse.setRepeatCount(ValueAnimator.INFINITE);

        if (CastService.active) {
            enterCastingUi();
        } else {
            if (!onWifi()) showBanner("未连接 WiFi：请先连接投影仪所在的同一 WiFi", false);
            startDiscovery();
        }
        maybeAskNotifForQuickCard();
        handleEntryIntent(getIntent());
    }

    // ================= v0.11.4：右侧贴边可上下拖动的悬浮「遥控」按钮（右手拇指区） =================
    private void buildRemoteFab(final FrameLayout root) {
        final int size = Ui.dp(this, 54);
        remoteFab = Ui.text(this, "遥控", 12.5f, 0xFFFFFFFF, Ui.W_BOLD);
        remoteFab.setGravity(Gravity.CENTER);
        remoteFab.setBackground(Ui.ripple(this,
                Ui.gradientV(this, Ui.ACCENT, Ui.ACCENT2, size / 2f, 1.2f, 0x55FFFFFF), size / 2f, 0x66FFFFFF));
        remoteFab.setElevation(Ui.dp(this, 8));
        remoteFab.setClickable(true);
        final FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(size, size);
        lp.gravity = Gravity.END | Gravity.TOP;
        lp.rightMargin = Ui.dp(this, 4);
        final int screenH = getResources().getDisplayMetrics().heightPixels;
        lp.topMargin = (int) (screenH * 0.66f) - size / 2;
        root.addView(remoteFab, lp);

        final int minTop = Ui.dp(this, 40);
        final int maxTop = Math.max(minTop, screenH - Ui.dp(this, 64) - size);
        remoteFab.setOnTouchListener(new View.OnTouchListener() {
            float downRawY;
            int startTop;
            boolean moved;

            @Override public boolean onTouch(View v, MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) {
                    downRawY = e.getRawY();
                    startTop = lp.topMargin;
                    moved = false;
                    v.setAlpha(0.85f);
                    return true;
                }
                if (a == MotionEvent.ACTION_MOVE) {
                    int dy = Math.round(e.getRawY() - downRawY);
                    if (Math.abs(dy) > Ui.dp(SenderActivity.this, 8)) moved = true;
                    if (moved) {
                        lp.topMargin = Math.max(minTop, Math.min(maxTop, startTop + dy));
                        remoteFab.setLayoutParams(lp);
                    }
                    return true;
                }
                if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                    v.setAlpha(1f);
                    if (!moved && a == MotionEvent.ACTION_UP) openRemote();
                    return true;
                }
                return false;
            }
        });
    }

    /** 后台探测投影仪端 App 版本并展示（不阻塞 UI；仅更新当前目标的显示） */
    private void probeReceiverVersion(final String ip) {
        if (ip == null || ip.isEmpty()) return;
        final int seq = ++probeSeq;
        new Thread(new Runnable() {
            @Override public void run() {
                String name = null;
                try {
                    JSONObject o = new JSONObject(httpGetString("http://" + ip + ":8767/version"));
                    name = o.optString("versionName", "");
                } catch (Exception ignore) { }
                if (name == null || name.isEmpty()) return;
                final String v = name;
                if (seq != probeSeq) return;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (probeSeq == seq && ip.equals(getTargetIp()) && recvVerText != null) {
                            recvVerText.setText("v" + v);
                        }
                    }
                });
            }
        }, "recv-version").start();
    }

    private String versionName() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Exception e) { return "?"; }
    }

    // ================= 头部 =================
    private void buildHeader(LinearLayout parent) {
        LinearLayout brand = Ui.row(this);
        TextView logo = Ui.text(this, "B", 14, Color.WHITE, Ui.W_BOLD);
        logo.setGravity(Gravity.CENTER);
        logo.setBackground(Ui.gradient(this, Ui.ACCENT, Ui.ACCENT2, 9));
        brand.addView(logo, new LinearLayout.LayoutParams(Ui.dp(this, 28), Ui.dp(this, 28)));
        TextView bn = Ui.text(this, "Beamling", 15, 0xFFD7E2F5, Ui.W_MED);
        bn.setLetterSpacing(0.02f);
        LinearLayout.LayoutParams bnlp = Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bnlp.leftMargin = Ui.dp(this, 9);
        brand.addView(bn, bnlp);
        brand.addView(new View(this), Ui.lpWeight(0, 1f));

        updateBtn = Ui.text(this, "检查更新", 12.5f, 0xFF9DBBFF, Ui.W_MED);
        updateBtn.setPadding(Ui.dp(this, 13), Ui.dp(this, 8), Ui.dp(this, 13), Ui.dp(this, 8));
        updateBtn.setBackground(Ui.ripple(this, Ui.round(this, Ui.ACCENT_TINT, 100), 100, 0x33FFFFFF));
        updateBtn.setClickable(true);
        updateBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { checkUpdate(); }
        });
        brand.addView(updateBtn);
        parent.addView(brand);

        headerTitle = Ui.col(this);
        TextView title = Ui.text(this, "投屏到投影仪", 24, Ui.TEXT, Ui.W_BOLD);
        title.setLetterSpacing(-0.01f);
        headerTitle.addView(title, Ui.mt(this, 16));
        TextView sub = Ui.text(this, "同一 WiFi 自动发现 · 局域网直连 · 不经过服务器", 12, Ui.SUB, Ui.W_REG);
        headerTitle.addView(sub, Ui.mt(this, 5));
        parent.addView(headerTitle);
    }

    private void showBanner(String msg, boolean error) {
        banner.setBackground(Ui.roundStroke(this, error ? Ui.DANGER_BG : 0xFF111C2E, 14, 1,
                error ? Ui.DANGER_STROKE : Ui.STROKE));
        banner.setPadding(Ui.dp(this, 14), Ui.dp(this, 11), Ui.dp(this, 14), Ui.dp(this, 11));
        bannerText.setTextColor(error ? 0xFFFCA5A5 : 0xFFB7C4D8);
        bannerText.setText(msg);
        banner.setVisibility(View.VISIBLE);
    }

    private void hideBanner() {
        banner.setVisibility(View.GONE);
    }

    // ================= 准备态 =================
    private void buildSetup(LinearLayout parent) {
        setupGroup = Ui.col(this);
        parent.addView(setupGroup, Ui.mt(this, 16));

        // ---- 设备卡片 ----
        LinearLayout devCard = Ui.card(this);
        LinearLayout devHead = Ui.row(this);
        devHead.addView(Ui.label(this, "投影仪"));
        devHead.addView(new View(this), Ui.lpWeight(0, 1f));
        searchBtn = Ui.text(this, "搜索中…", 12, 0xFF9DBBFF, Ui.W_MED);
        searchBtn.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        searchBtn.setBackground(Ui.ripple(this, Ui.round(this, Ui.ACCENT_TINT, 100), 100, 0x33FFFFFF));
        searchBtn.setClickable(true);
        searchBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startDiscovery(); }
        });
        scanBtn = Ui.text(this, "扫码投屏", 12, 0xFF9DBBFF, Ui.W_MED);
        scanBtn.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        scanBtn.setBackground(Ui.ripple(this, Ui.round(this, Ui.ACCENT_TINT, 100), 100, 0x33FFFFFF));
        scanBtn.setClickable(true);
        scanBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { requestScan(); }
        });
        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sblp.rightMargin = Ui.dp(this, 8);
        devHead.addView(scanBtn, sblp);
        devHead.addView(searchBtn);
        devCard.addView(devHead);

        deviceList = Ui.col(this);
        devCard.addView(deviceList, Ui.mt(this, 10));

        deviceStatus = Ui.text(this, "正在同一 WiFi 下搜索投影仪…", 12, Ui.SUB, Ui.W_REG);
        devCard.addView(deviceStatus, Ui.mt(this, 8));

        manualToggle = Ui.text(this, "找不到？手动输入 IP 地址", 12.5f, 0xFF8AB4FF, Ui.W_MED);
        manualToggle.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 4));
        manualToggle.setClickable(true);
        manualToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showManualRow(true);
                ipEdit.requestFocus();
            }
        });
        devCard.addView(manualToggle);

        manualRow = Ui.col(this);
        manualRow.setVisibility(View.GONE);
        ipEdit = new EditText(this);
        ipEdit.setHint("投影仪 IP，例如 192.168.1.50");
        ipEdit.setHintTextColor(Ui.MUTED);
        ipEdit.setTextColor(Ui.TEXT);
        ipEdit.setTextSize(15);
        ipEdit.setSingleLine(true);
        ipEdit.setImeOptions(EditorInfo.IME_ACTION_DONE);
        ipEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ipEdit.setPadding(Ui.dp(this, 14), Ui.dp(this, 11), Ui.dp(this, 14), Ui.dp(this, 11));
        ipEdit.setBackground(Ui.roundStroke(this, Ui.CARD2, 12, 1, Ui.STROKE));
        ipEdit.setText(preferredIp);
        ipEdit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                prefs.edit().putString("last_ip", s.toString().trim()).apply();
                if (!requesting && !CastService.active) startBtn.setText("开始投屏");
            }
        });
        manualRow.addView(ipEdit, Ui.mt(this, 8));
        devCard.addView(manualRow);
        setupGroup.addView(devCard);

        // ---- 投屏码卡片 ----
        LinearLayout pinCard = Ui.card(this);
        LinearLayout pinHead = Ui.row(this);
        pinHead.addView(Ui.label(this, "投屏码"));
        pinHead.addView(new View(this), Ui.lpWeight(0, 1f));
        TextView pinTip = Ui.text(this, "投影仪屏幕上的 4 位数字", 11.5f, Ui.MUTED, Ui.W_REG);
        pinHead.addView(pinTip);
        pinCard.addView(pinHead);

        pinView = new PinView(this);
        pinView.setPin(lastPin);
        pinView.setListener(new PinView.Listener() {
            @Override public void onPinChanged(String pin) {
                prefs.edit().putString("last_pin", pin).apply();
                if (pinView.isError()) pinView.setError(false);
                if (banner.getVisibility() == View.VISIBLE) hideBanner();
                if (!requesting && !CastService.active) startBtn.setText("开始投屏");
            }
            @Override public void onPinComplete(String pin) {
                prefs.edit().putString("last_pin", pin).apply();
            }
        });
        // 投屏码输入框限宽居中（宽屏不拉成长条）
        float density = getResources().getDisplayMetrics().density;
        int pageWdp = Math.min((int) (getResources().getDisplayMetrics().widthPixels / density), 560);
        int innerDp = pageWdp - 40 - 32;
        int pinWdp = Math.max(210, Math.min(300, innerDp));
        LinearLayout.LayoutParams pinLp = new LinearLayout.LayoutParams(Ui.dp(this, pinWdp), LinearLayout.LayoutParams.WRAP_CONTENT);
        pinLp.topMargin = Ui.dp(this, 10);
        pinLp.gravity = Gravity.CENTER_HORIZONTAL;
        pinCard.addView(pinView, pinLp);
        setupGroup.addView(pinCard, Ui.mt(this, 12));

        // ---- 画质卡片（3 段紧凑选择） ----
        LinearLayout qCard = Ui.card(this);
        qCard.addView(Ui.label(this, "画质"));
        LinearLayout qRow = Ui.row(this);
        qRow.setGravity(Gravity.CENTER);
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            LinearLayout c = Ui.col(this);
            c.setGravity(Gravity.CENTER_HORIZONTAL);
            c.setPadding(Ui.dp(this, 5), Ui.dp(this, 11), Ui.dp(this, 5), Ui.dp(this, 11));
            c.setMinimumHeight(Ui.dp(this, 58));
            c.setClickable(true);
            c.setFocusable(true);
            qTitle[i] = Ui.text(this, Q_NAMES[i], 14, Ui.TEXT, Ui.W_BOLD);
            qTitle[i].setGravity(Gravity.CENTER);
            qL1[i] = Ui.text(this, Q_SEG[i], 10.5f, Ui.SUB, Ui.W_REG);
            qL1[i].setGravity(Gravity.CENTER);
            c.addView(qTitle[i]);
            c.addView(qL1[i], Ui.mt(this, 3));
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    quality = idx;
                    prefs.edit().putInt("quality", idx).apply();
                    refreshQualityUi();
                }
            });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) clp.leftMargin = Ui.dp(this, 8);
            qRow.addView(c, clp);
            qCards[i] = c;
        }
        qCard.addView(qRow, Ui.mt(this, 10));
        qualityNote = Ui.text(this, "", 11.5f, Ui.MUTED, Ui.W_REG);
        qCard.addView(qualityNote, Ui.mt(this, 10));
        setupGroup.addView(qCard, Ui.mt(this, 12));

        // ---- 主按钮 ----
        startBtn = Ui.primaryButton(this, "开始投屏");
        startBtn.setTextSize(16.5f);
        startBtn.setPadding(Ui.dp(this, 18), Ui.dp(this, 14), Ui.dp(this, 18), Ui.dp(this, 14));
        startBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!requesting) startCast();
            }
        });
        setupGroup.addView(startBtn, Ui.mt(this, 16));

        TextView trust = Ui.text(this, "只在你家局域网直连，不经过任何服务器 · 无时长限制", 11.5f, Ui.MUTED, Ui.W_REG);
        trust.setGravity(Gravity.CENTER);
        setupGroup.addView(trust, Ui.mt(this, 10));

        // ---- 投影仪控制（紧凑：待机 / 唤醒 / 自动对焦） ----
        LinearLayout pwrCard = Ui.card(this);
        LinearLayout pwrHead = Ui.row(this);
        pwrHead.addView(Ui.label(this, "投影仪控制"));
        pwrHead.addView(new View(this), Ui.lpWeight(0, 1f));
        pwrHead.addView(Ui.text(this, "HTTP 8767", 10.5f, Ui.MUTED, Ui.W_REG));
        pwrCard.addView(pwrHead);

        LinearLayout pwrRow = Ui.row(this);
        powerSleepBtn = smallButton("待机", Ui.TEXT);
        powerWakeBtn = smallButton("唤醒", Ui.TEXT);
        focusBtn = smallButton("自动对焦", Ui.TEXT);
        powerSleepBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { projectorPower("sleep"); }
        });
        powerWakeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { projectorPower("wake"); }
        });
        focusBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { projectorFocus(); }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        pwrRow.addView(powerSleepBtn, slp);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        wlp.leftMargin = Ui.dp(this, 8);
        pwrRow.addView(powerWakeBtn, wlp);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.25f);
        flp.leftMargin = Ui.dp(this, 8);
        pwrRow.addView(focusBtn, flp);
        pwrCard.addView(pwrRow, Ui.mt(this, 10));

        // v0.11.3：投影仪未运行 Beamling 时远程启动（HTTP /show，连不上再由 root 辅助进程 LAN 8768 am start）
        launchBtn = smallButton("启动投影仪 Beamling", 0xFFDCE9FF);
        launchBtn.setBackground(Ui.ripple(this, Ui.roundStroke(this, 0xFF1A2A45, 12, 1, 0xFF35538A), 12, 0x33FFFFFF));
        launchBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { projectorLaunch(); }
        });
        pwrCard.addView(launchBtn, Ui.mt(this, 8));

        TextView pwrTip = Ui.text(this, "轻休眠保持联网，开播自动亮屏 · 自动对焦约 10–20 秒 · 未启动 Beamling 时可远程启动", 11.5f, Ui.MUTED, Ui.W_REG);
        pwrCard.addView(pwrTip, Ui.mt(this, 8));
        setupGroup.addView(pwrCard, Ui.mt(this, 12));

        // ---- 投影仪端 App（紧凑） ----
        LinearLayout appCard = Ui.card(this);
        LinearLayout appHead = Ui.row(this);
        appHead.addView(Ui.label(this, "投影仪端 App"));
        appHead.addView(new View(this), Ui.lpWeight(0, 1f));
        recvVerText = Ui.text(this, "未检测", 11.5f, Ui.MUTED, Ui.W_REG);
        appHead.addView(recvVerText);
        appCard.addView(appHead);

        upgradeBtn = smallButton("检测并升级投影仪端", Ui.TEXT);
        upgradeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { projectorUpgrade(); }
        });
        appCard.addView(upgradeBtn, Ui.mt(this, 10));

        TextView appTip = Ui.text(this, "把本机 App 推给投影仪升级 · 需投影仪端在线并在投影仪上确认", 11.5f, Ui.MUTED, Ui.W_REG);
        appCard.addView(appTip, Ui.mt(this, 8));
        setupGroup.addView(appCard, Ui.mt(this, 12));

        TextView foot = Ui.text(this, "Beamling v" + versionName() + " · 开源免费", 11, 0xFF4B5A70, Ui.W_REG);
        foot.setGravity(Gravity.CENTER);
        setupGroup.addView(foot, Ui.mt(this, 18));

        TextView switchRole = Ui.text(this, "本机是投影仪 / 电视？切换为接收端", 11.5f, 0xFF8AB4FF, Ui.W_MED);
        switchRole.setGravity(Gravity.CENTER);
        switchRole.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 6));
        switchRole.setClickable(true);
        switchRole.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    Intent it = new Intent(SenderActivity.this, MainActivity.class);
                    it.putExtra("role_chooser", true);
                    suppressIdleCard = true;
                    startActivity(it);
                } catch (Exception e) {
                    suppressIdleCard = false;
                    showBanner("无法打开角色切换：" + e.getMessage(), true);
                }
            }
        });
        setupGroup.addView(switchRole);
    }

    /** 紧凑次级按钮（工具卡片用，高度约 42dp） */
    private TextView smallButton(String label, int textColor) {
        TextView b = Ui.text(this, label, 14, textColor, Ui.W_MED);
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(this, 10), Ui.dp(this, 11), Ui.dp(this, 10), Ui.dp(this, 11));
        b.setBackground(Ui.ripple(this, Ui.roundStroke(this, Ui.CARD2, 12, 1, Ui.STROKE), 12, 0x33FFFFFF));
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    private void refreshQualityUi() {
        for (int i = 0; i < 3; i++) {
            boolean sel = i == quality;
            qCards[i].setBackground(sel
                    ? Ui.gradientV(this, 0xFF1C2E52, 0xFF14223A, 14, 1.6f, Ui.ACCENT)
                    : Ui.roundStroke(this, Ui.CARD2, 14, 1, Ui.STROKE_SOFT));
            qTitle[i].setTextColor(sel ? Color.WHITE : 0xFFCBD5E1);
            qL1[i].setTextColor(sel ? 0xFFBBD3FF : Ui.MUTED);
        }
        qualityNote.setText("当前「" + Q_NAMES[quality] + "」：" + Q_DESC[quality]);
    }

    // ================= 投屏态 =================
    private void buildCast(LinearLayout parent) {
        castGroup = Ui.col(this);
        castGroup.setVisibility(View.GONE);
        parent.addView(castGroup, Ui.mt(this, 18));

        LinearLayout hero = Ui.card(this);
        LinearLayout head = Ui.row(this);
        castDot = Ui.dot(this, Ui.OK, 9);
        head.addView(castDot);
        castState = Ui.text(this, "投屏中", 14, Ui.OK, Ui.W_MED);
        LinearLayout.LayoutParams cslp = Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cslp.leftMargin = Ui.dp(this, 8);
        head.addView(castState, cslp);
        head.addView(new View(this), Ui.lpWeight(0, 1f));
        castMode = Ui.pill(this, "标准", 11, 0xFF9DBBFF, Ui.ACCENT_TINT);
        head.addView(castMode);
        hero.addView(head);

        castDevice = Ui.text(this, "", 12.5f, Ui.SUB, Ui.W_REG);
        hero.addView(castDevice, Ui.mt(this, 10));

        castTimer = Ui.text(this, "00:00", 46, Ui.TEXT, Ui.W_LIGHT);
        castTimer.setLetterSpacing(0.03f);
        hero.addView(castTimer, Ui.mt(this, 8));

        LinearLayout grid1 = Ui.row(this);
        LinearLayout grid2 = Ui.row(this);
        grid2.setPadding(0, Ui.dp(this, 10), 0, 0);
        LinearLayout c0 = statCell(0, "画面");
        LinearLayout c1 = statCell(1, "实时码率");
        LinearLayout c2 = statCell(2, "声音");
        LinearLayout c3 = statCell(3, "端到端延迟");
        LinearLayout.LayoutParams a = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams b = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        b.leftMargin = Ui.dp(this, 10);
        LinearLayout.LayoutParams c = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams d = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        d.leftMargin = Ui.dp(this, 10);
        grid1.addView(c0, a);
        grid1.addView(c1, b);
        grid2.addView(c2, c);
        grid2.addView(c3, d);
        hero.addView(grid1, Ui.mt(this, 14));
        hero.addView(grid2);

        LinearLayout linkRow = Ui.row(this);
        linkDot = Ui.dot(this, Ui.OK, 7);
        linkRow.addView(linkDot);
        castLink = Ui.text(this, "连接稳定", 12, Ui.SUB, Ui.W_REG);
        LinearLayout.LayoutParams cllp = Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cllp.leftMargin = Ui.dp(this, 8);
        linkRow.addView(castLink, cllp);
        hero.addView(linkRow, Ui.mt(this, 14));
        hero.setClickable(true);
        hero.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showCastDetails(); }
        });
        castGroup.addView(hero);

        // ---- 投屏中画质热切换（不中断会话、不重新申请录屏授权）----
        castQRow = Ui.row(this);
        castQRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView qLabel = Ui.text(this, "画质", 12, Ui.SUB, Ui.W_MED);
        castQRow.addView(qLabel);
        castQRow.addView(new View(this), Ui.lpWeight(0, 1f));
        LinearLayout qSeg = Ui.row(this);
        qSeg.setBackground(Ui.round(this, Ui.CARD2, 100));
        int qpad = Ui.dp(this, 3);
        qSeg.setPadding(qpad, qpad, qpad, qpad);
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView t = Ui.text(this, Q_NAMES[i], 12.5f, Ui.SUB, Ui.W_MED);
            t.setGravity(Gravity.CENTER);
            int px = Ui.dp(this, 14), py = Ui.dp(this, 8);
            t.setPadding(px, py, px, py);
            t.setClickable(true);
            t.setFocusable(true);
            t.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { switchCastQuality(idx); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            qSeg.addView(t, lp);
            castQ[i] = t;
        }
        castQRow.addView(qSeg);
        castGroup.addView(castQRow, Ui.mt(this, 12));
        refreshCastQualityUi();

        LinearLayout ctrlRow = Ui.row(this);
        muteBtn = Ui.secondaryButton(this, "静音", Ui.TEXT);
        // 连接中先占位（INVISIBLE），避免连上后静音按钮出现导致「最小化」宽度跳动
        muteBtn.setVisibility(View.INVISIBLE);
        muteBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                CastService.muted = !CastService.muted;
                refreshCastUi();
            }
        });
        minimizeBtn = Ui.secondaryButton(this, "最小化", Ui.TEXT);
        minimizeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { moveTaskToBack(true); }
        });
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        ctrlRow.addView(muteBtn, mlp);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        nlp.leftMargin = Ui.dp(this, 10);
        ctrlRow.addView(minimizeBtn, nlp);
        castGroup.addView(ctrlRow, Ui.mt(this, 14));

        // 长按停止：按钮内白色进度随按住时间填充（约 0.65 秒），松手即复位
        stopWrap = new FrameLayout(this);
        stopWrap.setBackground(Ui.ripple(this,
                Ui.gradientV(this, 0xFFF87171, 0xFFDC3D43, 16, 1, 0x22FFFFFF), 16, 0x55FFFFFF));
        stopWrap.setClipToOutline(true);
        stopWrap.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
        stopWrap.setClickable(true);
        stopFill = new View(this);
        stopFill.setBackground(Ui.round(this, 0x40FFFFFF, 16));
        FrameLayout.LayoutParams fillLp = new FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT);
        stopWrap.addView(stopFill, fillLp);
        stopBtn = Ui.text(this, "长按停止投屏", 16, Color.WHITE, Ui.W_MED);
        stopBtn.setGravity(Gravity.CENTER);
        stopWrap.addView(stopBtn, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        final boolean[] holding = new boolean[1];
        stopWrap.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, android.view.MotionEvent e) {
                int a = e.getActionMasked();
                if (a == android.view.MotionEvent.ACTION_DOWN) {
                    if (holding[0]) return true;
                    holding[0] = true;
                    v.setPressed(true);
                    stopBtn.setText("继续长按停止投屏…");
                    int full = v.getWidth();
                    if (full <= 0) full = Ui.dp(SenderActivity.this, 320);
                    if (stopFill.getLayoutParams().width != 0) {
                        stopFill.getLayoutParams().width = 0;
                        stopFill.requestLayout();
                    }
                    if (stopAnim != null) stopAnim.cancel();
                    stopAnim = ValueAnimator.ofInt(0, full);
                    stopAnim.setDuration(650);
                    stopAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                        @Override public void onAnimationUpdate(ValueAnimator an) {
                            int w = (Integer) an.getAnimatedValue();
                            android.view.ViewGroup.LayoutParams lp = stopFill.getLayoutParams();
                            lp.width = w;
                            stopFill.setLayoutParams(lp);
                        }
                    });
                    stopAnim.start();
                    handler.postDelayed(new Runnable() {
                        @Override public void run() {
                            if (!holding[0]) return;
                            holding[0] = false;
                            stopCast();
                        }
                    }, 650);
                    return true;
                }
                if (a == android.view.MotionEvent.ACTION_UP || a == android.view.MotionEvent.ACTION_CANCEL) {
                    boolean wasHolding = holding[0];
                    holding[0] = false;
                    v.setPressed(false);
                    if (stopAnim != null) stopAnim.cancel();
                    android.view.ViewGroup.LayoutParams lp = stopFill.getLayoutParams();
                    lp.width = 0;
                    stopFill.setLayoutParams(lp);
                    if (stopBtn != null) stopBtn.setText("长按停止投屏");
                    if (a == android.view.MotionEvent.ACTION_UP && wasHolding) {
                        showBanner("按住约 0.6 秒停止投屏（防误触）", false);
                    }
                    return true;
                }
                return false;
            }
        });
        LinearLayout.LayoutParams swlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 52));
        swlp.topMargin = Ui.dp(this, 10);
        castGroup.addView(stopWrap, swlp);

        TextView hint = Ui.text(this, "点仪表盘看链路详情 · 切后台/锁屏继续投屏 · 通知栏可静音/停止", 11.5f, Ui.MUTED, Ui.W_REG);
        hint.setGravity(Gravity.CENTER);
        castGroup.addView(hint, Ui.mt(this, 12));
    }

    private LinearLayout statCell(int idx, String label) {
        LinearLayout cell = Ui.col(this);
        cell.setBackground(Ui.roundStroke(this, Ui.CARD2, 16, 1, Ui.STROKE_SOFT));
        int p = Ui.dp(this, 14);
        cell.setPadding(p, p, p, p);
        TextView l = Ui.text(this, label, 11, Ui.MUTED, Ui.W_MED);
        l.setLetterSpacing(0.05f);
        TextView v = Ui.text(this, "—", 19, Ui.TEXT, Ui.W_MED);
        cell.addView(l);
        cell.addView(v, Ui.mt(this, 6));
        statLabels[idx] = l;
        statVals[idx] = v;
        return cell;
    }

    private void enterCastingUi() {
        castingUi = true;
        uiStartAt = SystemClock.uptimeMillis();
        hideBanner();
        headerTitle.setVisibility(View.GONE);
        updateBtn.setVisibility(View.GONE);
        setupGroup.setVisibility(View.GONE);
        castGroup.setVisibility(View.VISIBLE);
        stopBtn.setText("长按停止投屏");
        if (stopAnim != null) stopAnim.cancel();
        if (stopFill != null) {
            android.view.ViewGroup.LayoutParams lp = stopFill.getLayoutParams();
            lp.width = 0;
            stopFill.setLayoutParams(lp);
        }
        castPulse.start();
        refreshCastQualityUi();
        refreshCastUi();
        // 立即启动状态 ticker（不能只依赖 onResume：某些机型录屏授权弹窗不触发 pause/resume，
        // 或 onResume 先于 onActivityResult，否则投屏仪表盘不刷新、静音按钮不出现、中断无提示）
        handler.removeCallbacks(ticker);
        handler.post(ticker);
        scroll.post(new Runnable() {
            @Override public void run() { scroll.scrollTo(0, 0); }
        });
    }

    private void showSetupUi() {
        castingUi = false;
        castPulse.cancel();
        castDot.setAlpha(1f);
        castGroup.setVisibility(View.GONE);
        headerTitle.setVisibility(View.VISIBLE);
        updateBtn.setVisibility(View.VISIBLE);
        setupGroup.setVisibility(View.VISIBLE);
        handler.removeCallbacks(ticker);
        searchBtn.setText(devices.isEmpty() ? "搜索" : "重新搜索");
        if (devices.isEmpty() && manualRow.getVisibility() != View.VISIBLE) {
            showManualRow(true);
        }
        scroll.post(new Runnable() {
            @Override public void run() { scroll.scrollTo(0, 0); }
        });
    }

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!castingUi) return;
            long now = SystemClock.uptimeMillis();
            if (!CastService.active) {
                if (CastService.lastError == null && now - uiStartAt < 2500) {
                    handler.postDelayed(this, 200);
                    return;
                }
                String err = CastService.lastError;
                showSetupUi();
                startBtn.setText("重新连接");
                if (err != null && !err.isEmpty()) {
                    boolean pinErr = err.contains("投屏码");
                    if (pinErr) pinView.setError(true);
                    showBanner(err, true);
                } else {
                    showBanner("投屏已结束", false);
                }
                return;
            }
            refreshCastUi();
            handler.postDelayed(this, 250);
        }
    };

    /** 投屏中切换画质：交给 CastService 主循环重建编码器并下发 type5 重配置，会话与录屏授权都不中断 */
    private void switchCastQuality(int idx) {
        if (idx < 0 || idx > 2) return;
        if (!CastService.active || !CastService.connected) {
            showBanner("投屏通道建立后才能切换画质", false);
            return;
        }
        if (idx == CastService.requestedQuality()) return;
        quality = idx;
        prefs.edit().putInt("quality", idx).apply();
        refreshQualityUi();
        refreshCastQualityUi();
        CastService.requestQuality(idx);
        showBanner("已切换为「" + Q_NAMES[idx] + "」：" + Q_DESC[idx], false);
    }

    private void refreshCastQualityUi() {
        // 主循环消费 pendingQuality 前也高亮目标档位，避免点按后按钮「回弹」到旧档位
        int cur = CastService.active ? CastService.requestedQuality() : quality;
        for (int i = 0; i < 3; i++) {
            if (castQ[i] == null) continue;
            boolean sel = i == cur;
            castQ[i].setTextColor(sel ? 0xFFFFFFFF : Ui.SUB);
            castQ[i].setBackground(Ui.ripple(this,
                    Ui.round(this, sel ? Ui.ACCENT : Color.TRANSPARENT, 100), 100, 0x33FFFFFF));
        }
    }

    private void refreshCastUi() {
        if (!castingUi) return;
        boolean connected = CastService.active && CastService.connected;
        if (!connected) {
            castState.setText("正在连接投影仪…");
            castState.setTextColor(0xFF9DBBFF);
            castDot.setBackground(Ui.round(this, Ui.ACCENT, 100));
            castMode.setText(Q_NAMES[quality]);
            refreshCastQualityUi();
            castDevice.setText(targetLabel());
            castTimer.setText("00:00");
            statLabels[0].setText("画面");
            statVals[0].setText("—");
            statVals[1].setText("—");
            statVals[2].setText("—");
            statVals[3].setText("—");
            muteBtn.setVisibility(View.INVISIBLE);
            linkDot.setBackground(Ui.round(this, Ui.ACCENT, 100));
            castLink.setText("正在建立投屏通道…");
            return;
        }
        castState.setText("投屏中");
        castState.setTextColor(Ui.OK);
        castDot.setBackground(Ui.round(this, Ui.OK, 100));
        castMode.setText(Q_NAMES[CastService.curQuality] + " · " + (CastService.curHevc ? "H.265" : "H.264"));
        // 仅在画质请求已被主循环消费后反向同步本地档位；pending 期间保留用户刚选的目标
        if (!CastService.qualityPending() && quality != CastService.curQuality) {
            quality = CastService.curQuality;
            prefs.edit().putInt("quality", quality).apply();
            refreshQualityUi();
        }
        refreshCastQualityUi();
        castDevice.setText(targetLabel());
        long sec = Math.max(0, (System.currentTimeMillis() - CastService.startedAt) / 1000);
        castTimer.setText(String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60));

        statLabels[0].setText("画面 · " + (CastService.curHevc ? "H.265" : "H.264"));
        statVals[0].setText(CastService.curW + "×" + CastService.curH);
        statVals[1].setText(String.format(Locale.US, "%.1f Mbps", CastService.curBitrate / 1000000.0));
        boolean audio = CastService.curAudio;
        statVals[2].setText(!audio ? "无声" : (CastService.muted ? "已静音" : "带声音"));
        if (muteBtn != null) {
            muteBtn.setVisibility(audio ? View.VISIBLE : View.GONE);
            muteBtn.setText(CastService.muted ? "取消静音" : "静音");
            muteBtn.setTextColor(CastService.muted ? Ui.WARN : Ui.TEXT);
        }
        if (!CastService.curFeedback) {
            statVals[3].setText("—");
            linkDot.setBackground(Ui.round(this, Ui.WARN, 100));
            castLink.setText("已连接 · 接收端为旧版，无实时反馈");
        } else if (CastService.curLatencyMs < 0) {
            statVals[3].setText("静止");
            linkDot.setBackground(Ui.round(this, Ui.OK, 100));
            castLink.setText("连接稳定 · 画面静止时不计延迟");
        } else {
            int lat = CastService.curLatencyMs;
            statVals[3].setText(lat + " ms");
            if (lat > 350 || CastService.curRxQueue > 5) {
                linkDot.setBackground(Ui.round(this, Ui.WARN, 100));
                castLink.setText("网络偏慢 · 正在自动降低码率");
            } else if (lat < 130) {
                linkDot.setBackground(Ui.round(this, Ui.OK, 100));
                castLink.setText("连接优秀 · 画面流畅跟手");
            } else {
                linkDot.setBackground(Ui.round(this, Ui.CYAN, 100));
                castLink.setText("连接良好 · 延迟正常");
            }
        }
    }

    private String targetLabel() {
        String ip = getTargetIp();
        String name = prefs.getString("last_name", "");
        if (name != null && !name.isEmpty() && ip.equals(preferredIp)) return name + " · " + ip + ":8765";
        return ip + ":8765";
    }

    // ================= 发现 =================
    private String getTargetIp() {
        String man = ipEdit != null ? ipEdit.getText().toString().trim() : "";
        return man;
    }

    private boolean onWifi() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            return nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Exception e) {
            return true;
        }
    }

    private void startDiscovery() {
        if (discovering) return;
        if (CastService.active) return;
        discovering = true;
        final int session = ++discoverySession;
        final String preferred = getTargetIp();
        devices.clear();
        rebuildDeviceList();
        deviceStatus.setText("正在搜索同一 WiFi 下的投影仪…");
        searchBtn.setText("搜索中…");
        searchBtn.setAlpha(0.6f);

        new Thread(new Runnable() {
            @Override public void run() {
                DatagramSocket ds = null;
                long foundAt = 0L;
                try {
                    ds = new DatagramSocket(null);
                    ds.setReuseAddress(true);
                    try {
                        ds.bind(new InetSocketAddress(DISCOVERY_PORT));
                        ds.setBroadcast(true);
                    } catch (Exception be) {
                        try { ds.close(); } catch (Exception ignore) { }
                        ds = new DatagramSocket();
                        ds.setBroadcast(true);
                    }
                    ds.setSoTimeout(160);
                    byte[] probe = ("BEAMLING_DISCOVER|v" + versionName()).getBytes("UTF-8");
                    long end = System.currentTimeMillis() + 3200;
                    long nextProbe = 0;
                    while (System.currentTimeMillis() < end && discovering && session == discoverySession) {
                        long now = System.currentTimeMillis();
                        if (now >= nextProbe) {
                            try {
                                ds.send(new DatagramPacket(probe, probe.length,
                                        InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT));
                            } catch (Exception ignore) { }
                            nextProbe = now + 520;
                        }
                        if (foundAt > 0 && now - foundAt > 800) break;
                        DatagramPacket p = new DatagramPacket(new byte[512], 512);
                        try {
                            ds.receive(p);
                        } catch (SocketTimeoutException te) {
                            continue;
                        } catch (Exception re) {
                            break;
                        }
                        String msg = new String(p.getData(), 0, p.getLength(), "UTF-8");
                        if (msg.startsWith("BEAMLING|")) {
                            String[] parts = msg.split("\\|");
                            if (parts.length >= 2) {
                                int port = 8765;
                                try { port = Integer.parseInt(parts[1].trim()); } catch (Exception ignore) { }
                                String name = parts.length >= 3 && !parts[2].trim().isEmpty()
                                        ? parts[2].trim() : "投影仪";
                                final Device dev = new Device(p.getAddress().getHostAddress(), name, port);
                                if (foundAt == 0) foundAt = System.currentTimeMillis();
                                runOnUiThread(new Runnable() {
                                    @Override public void run() {
                                        if (session != discoverySession) return;
                                        onDeviceFound(dev, preferred);
                                    }
                                });
                            }
                        }
                    }
                } catch (Exception ignore) {
                } finally {
                    try { if (ds != null) ds.close(); } catch (Exception ignore) { }
                    discovering = false;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (session != discoverySession) return;
                            searchBtn.setText(devices.isEmpty() ? "重新搜索" : "重新搜索");
                            searchBtn.setAlpha(1f);
                            if (devices.isEmpty()) {
                                deviceStatus.setText("未发现投影仪 · 确认等待界面已打开，或手动输入 IP 地址");
                                showManualRow(true);
                                rebuildDeviceList();
                            } else {
                                deviceStatus.setText("已发现 " + devices.size() + " 台 · 点选可切换");
                                probeReceiverVersion(getTargetIp());
                            }
                        }
                    });
                }
            }
        }, "discovery").start();
    }

    private void showManualRow(boolean show) {
        if (manualRow == null) return;
        manualRow.setVisibility(show ? View.VISIBLE : View.GONE);
        if (manualToggle != null) manualToggle.setVisibility(show ? View.GONE : View.VISIBLE);
    }

    private void onDeviceFound(Device d, String preferredIpSnapshot) {
        if (devices.containsKey(d.ip)) return;
        devices.put(d.ip, d);
        String cur = getTargetIp();
        // 只在目标为空（首次使用）时自动选中；已有手动/IP 记忆则不覆盖用户输入
        if (cur.isEmpty()) {
            selectDevice(d, true);
        } else {
            rebuildDeviceList();
        }
        deviceStatus.setText("已发现 " + devices.size() + " 台 · 点选可切换");
        if (manualToggle != null) manualToggle.setText("没有找到？手动输入 IP 地址");
        if (devices.size() > 0) showManualRow(false);
    }

    private void selectDevice(Device d, boolean silent) {
        ipEdit.setText(d.ip);
        preferredIp = d.ip;
        prefs.edit().putString("last_ip", d.ip).putString("last_name", d.name).apply();
        rebuildDeviceList();
        if (!silent) hideBanner();
        probeReceiverVersion(d.ip);
    }

    private void rebuildDeviceList() {
        deviceList.removeAllViews();
        if (devices.isEmpty()) {
            return;
        }
        String cur = getTargetIp();
        List<Device> list = new ArrayList<Device>(devices.values());
        for (int i = 0; i < list.size(); i++) {
            final Device d = list.get(i);
            boolean sel = d.ip.equals(cur);
            LinearLayout row = Ui.row(this);
            row.setPadding(Ui.dp(this, 13), Ui.dp(this, 11), Ui.dp(this, 13), Ui.dp(this, 11));
            row.setBackground(sel
                    ? Ui.roundStroke(this, 0xFF172947, 15, 1.6f, Ui.ACCENT)
                    : Ui.roundStroke(this, Ui.CARD2, 15, 1, Ui.STROKE_SOFT));
            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { selectDevice(d, false); }
            });

            TextView radio = Ui.text(this, sel ? "●" : "○", 15, sel ? Ui.ACCENT : Ui.MUTED, Ui.W_REG);
            row.addView(radio);
            LinearLayout texts = Ui.col(this);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            tlp.leftMargin = Ui.dp(this, 10);
            texts.addView(Ui.text(this, d.name, 14.5f, Ui.TEXT, Ui.W_MED));
            texts.addView(Ui.text(this, d.ip + " · 端口 " + d.port, 11.5f, Ui.SUB, Ui.W_REG), Ui.mt(this, 3));
            row.addView(texts, tlp);

            TextView tag = Ui.pill(this, sel ? "已选择" : "选择", 10.5f,
                    sel ? 0xFF9DBBFF : Ui.MUTED, sel ? Ui.ACCENT_TINT : 0x14182436);
            row.addView(tag);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) rlp.topMargin = Ui.dp(this, 8);
            deviceList.addView(row, rlp);
        }
    }

    // ================= 权限与投屏启动 =================
    private void startCast() {
        final String ip = getTargetIp();
        final String pin = pinView.getPin();
        if (ip.isEmpty()) {
            showBanner("请先选择投影仪；没搜到时点「手动输入 IP 地址」填写投影仪 IP", true);
            showManualRow(true);
            scroll.post(new Runnable() {
                @Override public void run() { scroll.smoothScrollTo(0, 0); }
            });
            return;
        }
        if (pin.length() != 4) {
            pinView.setError(true);
            pinView.focusInput();
            showBanner("请输入投影仪屏幕上显示的 4 位投屏码", true);
            return;
        }
        if (CastService.active) {
            enterCastingUi();
            return;
        }
        prefs.edit().putString("last_ip", ip).putString("last_pin", pin).apply();

        if (Build.VERSION.SDK_INT >= 33 && !askedNotif
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            askedNotif = true;
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
            return;
        }
        if (Build.VERSION.SDK_INT >= 29 && !askedAudio
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            askedAudio = true;
            showBanner("系统将询问「录音」权限：仅用于内录投屏声音，不会打开麦克风", false);
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
            return;
        }
        requestProjection(ip, pin);
    }

    private void requestProjection(String ip, String pin) {
        try {
            requesting = true;
            startBtn.setText("请在系统弹窗中允许录屏…");
            startBtn.setAlpha(0.72f);
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION);
        } catch (Exception e) {
            restoreStartBtn();
            showBanner("无法请求录屏权限：" + e, true);
        }
    }

    private void restoreStartBtn() {
        requesting = false;
        startBtn.setText("开始投屏");
        startBtn.setAlpha(1f);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIF_CARD) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (!granted) showBanner("未允许通知：切到后台后不会显示 Beamling 快捷卡片（可到系统设置中开启）", false);
            return;
        }
        if (requestCode == REQ_CAMERA) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                openScanner();
            } else {
                showBanner("未授权相机，无法扫码（可手动输入 IP 与投屏码）", true);
            }
            return;
        }
        if (requestCode == REQ_AUDIO) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            audioDenied = !granted;
            if (granted) hideBanner();
            else showBanner("未授权录音：将以无声方式投屏（仅系统内录，不会打开麦克风）", false);
        }
        // 无论是否授予都继续下一步（权限被拒只影响对应能力，不阻断投屏）
        startCast();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SCAN) {
            if (resultCode == RESULT_OK && data != null) {
                String text = data.getStringExtra(ScanActivity.EXTRA_RESULT);
                applyScanResult(text);
            }
            return;
        }
        if (requestCode != REQ_PROJECTION) return;
        restoreStartBtn();
        if (resultCode == RESULT_OK && data != null) {
            String ip = getTargetIp();
            String pinStr = pinView.getPin();
            int pinVal = 0;
            try { pinVal = Integer.parseInt(pinStr); } catch (Exception ignore) { }
            Device d = devices.get(ip);
            int port = d != null ? d.port : 8765;
            Intent svc = new Intent(this, CastService.class);
            svc.putExtra("code", resultCode);
            svc.putExtra("data", data);
            svc.putExtra("ip", ip);
            svc.putExtra("port", port);
            svc.putExtra("quality", quality);
            svc.putExtra("pin", pinVal);
            try {
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                else startService(svc);
            } catch (Exception e) {
                showBanner("启动投屏服务失败：" + e.getMessage(), true);
                return;
            }
            enterCastingUi();
        } else {
            showBanner("已取消录屏授权，未开始投屏", false);
        }
    }

    private void stopCast() {
        CastService.lastError = null;
        try { stopService(new Intent(this, CastService.class)); } catch (Exception ignore) { }
        // 让 UI 立即响应；服务线程稍后完成释放
        CastService.active = false;
        CastService.connected = false;
        showSetupUi();
        startBtn.setText("开始投屏");
        showBanner("已停止投屏", false);
    }

    // ================= v0.13.0：通知栏快捷卡片（后台待命卡片 + 打开遥控器） =================
    /** 首次启动时申请一次通知权限（Android 13+）：未开始的投屏也能在后台常驻快捷卡片 */
    private void maybeAskNotifForQuickCard() {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED
                    && !prefs.getBoolean("quick_notif_asked", false)) {
                prefs.edit().putBoolean("quick_notif_asked", true).apply();
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF_CARD);
            }
        } catch (Throwable ignore) { }
    }

    /** 处理通知栏入口 intent（冷启动 onCreate 与 onNewIntent 共用）：带 open_remote 则回到页面后自动弹遥控面板 */
    private void handleEntryIntent(Intent it) {
        if (it == null || !it.getBooleanExtra(SenderNotify.EXTRA_OPEN_REMOTE, false)) return;
        it.removeExtra(SenderNotify.EXTRA_OPEN_REMOTE); // 消费掉，避免页面重建时重复弹面板
        if (remoteFab == null) return;
        remoteFab.post(new Runnable() {
            @Override public void run() {
                if (isFinishing() || isDestroyed()) return;
                openRemote();
            }
        });
    }

    // ================= v0.11.0：遥控器入口 + 链路详情 =================
    private void openRemote() {
        String ip = getTargetIp();
        if (ip.isEmpty()) {
            showBanner("请先选择投影仪或填写 IP，再打开遥控器", true);
            return;
        }
        String pin = pinView != null ? pinView.getPin() : "";
        if (pin.length() != 4) pin = lastPin != null ? lastPin : "";
        if (pin.length() != 4) {
            showBanner("请先输入 4 位投屏码（遥控器请求会校验投屏码）", true);
            return;
        }
        try {
            Intent it = new Intent(this, RemoteActivity.class);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            it.putExtra(RemoteActivity.EXTRA_IP, ip);
            it.putExtra(RemoteActivity.EXTRA_PIN, pin);
            it.putExtra(RemoteActivity.EXTRA_NAME, prefs.getString("last_name", ""));
            it.putExtra(RemoteActivity.EXTRA_PORT, 8767);
            startActivity(it);
        } catch (Exception e) {
            showBanner("无法打开遥控器：" + e.getMessage(), true);
        }
    }

    private void showCastDetails() {
        StringBuilder sb = new StringBuilder();
        long sec = CastService.startedAt > 0 ? Math.max(0, (System.currentTimeMillis() - CastService.startedAt) / 1000) : 0;
        sb.append("设备：").append(targetLabel()).append("\n");
        sb.append("画质档位：").append(Q_NAMES[CastService.active ? CastService.curQuality : quality])
                .append(" · ").append(CastService.curHevc ? "H.265" : "H.264").append("\n");
        sb.append("画面：").append(CastService.curW).append("×").append(CastService.curH).append("\n");
        sb.append(String.format(Locale.US, "实时码率：%.1f Mbps\n", CastService.curBitrate / 1000000.0));
        sb.append("声音：").append(!CastService.curAudio ? "无声" : (CastService.muted ? "已静音" : "带声音")).append("\n");
        sb.append("端到端延迟：").append(CastService.curLatencyMs < 0 ? "未知/静止" : CastService.curLatencyMs + " ms").append("\n");
        sb.append("接收队列深度：").append(CastService.curRxQueue).append(" 帧\n");
        sb.append("反馈通道：").append(CastService.curFeedback ? "已启用（协议 v3）" : "旧接收端/无反馈").append("\n");
        sb.append(String.format(Locale.US, "已投屏时长：%02d:%02d\n", sec / 60, sec % 60));
        sb.append("目标：").append(getTargetIp()).append(":8765");
        final String text = sb.toString();
        new android.app.AlertDialog.Builder(this)
                .setTitle("投屏链路详情")
                .setMessage(text)
                .setPositiveButton("复制诊断信息", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        try {
                            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("Beamling", text));
                            showBanner("已复制诊断信息", false);
                        } catch (Exception e) {
                            showBanner("复制失败：" + e.getMessage(), true);
                        }
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (CastService.active) {
            if (!castingUi) enterCastingUi();
            handler.removeCallbacks(ticker);
            handler.post(ticker);
        } else if (castingUi) {
            handler.removeCallbacks(ticker);
            handler.post(ticker);
        }
        if (pendingUpdate && !updateBusy) {
            if (Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls()) {
                pendingUpdate = false;
                checkUpdate();
            }
        }
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(ticker);
        super.onPause();
    }

    // v0.13.0：发送页可见时撤掉后台快捷卡片；退到后台且未在投屏时发常驻卡片（点击回应用 / 打开遥控器）
    @Override
    protected void onStart() {
        super.onStart();
        uiVisible = true;
        suppressIdleCard = false;
        SenderNotify.hideIdle(this);
    }

    @Override
    protected void onStop() {
        uiVisible = false;
        if (!CastService.active && !requesting && !suppressIdleCard) SenderNotify.showIdle(this);
        super.onStop();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleEntryIntent(intent);
    }

    // ================= 自更新（投影仪 8767） =================
    private void checkUpdate() {
        if (updateBusy) return;
        final String ip = getTargetIp();
        if (ip.isEmpty()) {
            showBanner("请先选择投影仪或填写 IP，再检查更新", true);
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            pendingUpdate = true;
            showBanner("请允许 Beamling「安装未知应用」，返回后自动继续检查更新", false);
            try {
                Intent si = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                si.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(si);
            } catch (Exception e) {
                showBanner("无法打开安装权限设置：" + e.getMessage(), true);
            }
            return;
        }
        updateBusy = true;
        showBanner("正在检查更新（" + ip + ":8767）…", false);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final int myVer = getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
                    String base = "http://" + ip + ":8767";
                    JSONObject o = new JSONObject(httpGetString(base + "/version"));
                    final int ver = o.optInt("versionCode", 0);
                    String verName = o.optString("versionName", "?");
                    String sha = o.optString("sha256", "");
                    if (ver <= myVer) {
                        runOnUiOnUiThread("已是最新版本（本机 v" + versionName() + "）", false);
                        return;
                    }
                    runOnUiOnUiThread("发现新版本 v" + verName + "，正在从投影仪下载…", false);
                    byte[] data = null;
                    String gotSha = "";
                    for (int attempt = 0; attempt < 2; attempt++) {
                        data = httpGetBytes(base + "/Beamling.apk");
                        gotSha = sha256Hex(data);
                        if (sha.isEmpty() || sha.equalsIgnoreCase(gotSha)) break;
                        Log.w("BeamlingS", "update sha mismatch attempt=" + attempt
                                + " expected=" + sha + " got=" + gotSha + " len=" + data.length);
                        if (attempt == 0) {
                            // 防止投影仪刚升级替换 APK 的瞬间拿到旧哈希/新文件，重取一次版本与安装包
                            try {
                                JSONObject o2 = new JSONObject(httpGetString(base + "/version"));
                                sha = o2.optString("sha256", sha);
                            } catch (Exception ignore) { }
                        }
                    }
                    if (!sha.isEmpty() && !sha.equalsIgnoreCase(gotSha)) {
                        runOnUiOnUiThread("更新包校验失败（SHA-256 不符），已重试仍未通过，请稍后再试", true);
                        return;
                    }
                    if (data == null || data.length < 1024 || data[0] != 'P' || data[1] != 'K') {
                        runOnUiOnUiThread("更新包无效（不是完整 APK），请稍后再试", true);
                        return;
                    }
                    final File out = UpdateProvider.apkFile(SenderActivity.this);
                    FileOutputStream fos = new FileOutputStream(out);
                    fos.write(data);
                    fos.close();
                    runOnUiOnUiThread("下载并校验完成，正在调起系统安装…", false);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            Uri apkUri = Uri.parse("content://" + UpdateProvider.AUTHORITY + "/update.apk");
                            Intent it = new Intent(Intent.ACTION_VIEW);
                            it.setDataAndType(apkUri, "application/vnd.android.package-archive");
                            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                            try { startActivity(it); }
                            catch (Exception e) { showBanner("无法调起安装器：" + e.getMessage(), true); }
                        }
                    });
                } catch (Exception e) {
                    runOnUiOnUiThread("检查更新失败：" + e.getMessage(), true);
                } finally {
                    updateBusy = false;
                }
            }
        }, "update-check").start();
    }

    // ================= 投影仪电源：待机 / 唤醒（HTTP 8767） =================
    private void projectorPower(final String action) {
        if (powerBusy) return;
        final String ip = getTargetIp();
        if (ip.isEmpty()) {
            showBanner("请先选择投影仪或填写 IP，再控制电源", true);
            return;
        }
        powerBusy = true;
        final boolean sleep = "sleep".equals(action);
        powerSleepBtn.setAlpha(0.55f);
        powerWakeBtn.setAlpha(0.55f);
        focusBtn.setAlpha(0.55f);
        launchBtn.setAlpha(0.55f);
        showBanner(sleep ? "正在让投影仪进入轻休眠…" : "正在唤醒投影仪…", false);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String body = httpGetString("http://" + ip + ":8767/" + action);
                    boolean ok = body != null && body.replace(" ", "").contains("\"ok\":true");
                    if (ok) {
                        runOnUiOnUiThread(sleep
                                ? "投影仪已进入轻休眠（Wi‑Fi 保持在线，再投屏会自动点亮）"
                                : "已发送唤醒，投影仪屏幕即将点亮并回到接收界面", false);
                    } else {
                        String err = "";
                        try { err = new JSONObject(body).optString("error", ""); } catch (Exception ignore) { }
                        runOnUiOnUiThread(powerError(err), true);
                    }
                } catch (Exception e) {
                    runOnUiOnUiThread("无法控制投影仪电源：" + friendlyPowerNetError(e), true);
                } finally {
                    powerBusy = false;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            powerSleepBtn.setAlpha(1f);
                            powerWakeBtn.setAlpha(1f);
                            focusBtn.setAlpha(1f);
                            launchBtn.setAlpha(1f);
                        }
                    });
                }
            }
        }, "projector-power").start();
    }

    private static String friendlyPowerNetError(Exception e) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        if (e instanceof SocketTimeoutException || m.contains("timed out")) return "投影仪无响应（可能已关机或不在同一 WiFi）";
        return m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    private static String powerError(String code) {
        if ("no_permission".equals(code)) {
            return "投影仪未开启轻休眠或未激活设备管理，无法软件待机（仍可用遥控器）";
        }
        if ("sleep_failed".equals(code)) {
            return "投影仪进入待机失败（机型可能不支持轻休眠）";
        }
        return "投影仪未允许该操作" + (code.isEmpty() ? "" : "（" + code + "）");
    }

    // ================= 扫码投屏 =================
    private void requestScan() {
        if (CastService.active) {
            showBanner("投屏中无法扫码；请先停止投屏", true);
            return;
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            return;
        }
        openScanner();
    }

    private void openScanner() {
        try {
            suppressIdleCard = true;
            startActivityForResult(new Intent(this, ScanActivity.class), REQ_SCAN);
        } catch (Exception e) {
            suppressIdleCard = false;
            showBanner("无法打开相机扫码：" + e.getMessage(), true);
        }
    }

    /** 处理扫码结果：识别投影仪 IP / 投屏码并自动开始投屏 */
    private void applyScanResult(String text) {
        final ScanUtil.Parsed p = ScanUtil.parse(text);
        if (p == null || p.ip == null || p.ip.isEmpty()) {
            showBanner("二维码无效：不是 Beamling 投屏二维码", true);
            return;
        }
        ipEdit.setText(p.ip);
        preferredIp = p.ip;
        prefs.edit().putString("last_ip", p.ip).apply();
        Device d = devices.get(p.ip);
        if (d == null) {
            d = new Device(p.ip, "投影仪", p.port);
            devices.put(p.ip, d);
        }
        rebuildDeviceList();
        probeReceiverVersion(p.ip);
        ipEdit.clearFocus();
        scroll.post(new Runnable() {
            @Override public void run() { scroll.smoothScrollTo(0, 0); }
        });
        if (p.pin != null && p.pin.length() == 4) {
            pinView.setPin(p.pin);
            prefs.edit().putString("last_pin", p.pin).apply();
            showBanner("已识别投影仪 " + p.ip + "，投屏码已自动填入，正在启动投屏…", false);
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!requesting && !CastService.active && p.ip.equals(getTargetIp())) startCast();
                }
            }, 400);
        } else {
            showBanner("已识别投影仪 " + p.ip + "，请核对并输入 4 位投屏码", false);
        }
    }

    // ================= 投影仪 Beamling：启动 / 切回（/show → LAN 8768 am start） =================
    private void projectorLaunch() {
        if (powerBusy) return;
        final String ip = getTargetIp();
        if (ip.isEmpty()) {
            showBanner("请先选择投影仪或填写 IP，再启动投影仪", true);
            return;
        }
        String pin = pinView != null ? pinView.getPin() : "";
        if (pin == null || pin.length() != 4) pin = lastPin != null ? lastPin : "";
        final String fpin = pin;
        powerBusy = true;
        powerSleepBtn.setAlpha(0.55f);
        powerWakeBtn.setAlpha(0.55f);
        focusBtn.setAlpha(0.55f);
        launchBtn.setAlpha(0.55f);
        showBanner("正在启动投影仪 Beamling…", false);
        new Thread(new Runnable() {
            @Override public void run() {
                String r;
                try {
                    r = ProjectorOpener.open(ip, 8767, fpin);
                } catch (Throwable t) {
                    r = ProjectorOpener.UNREACHABLE;
                }
                runOnUiOnUiThread(ProjectorOpener.friendly(r), !ProjectorOpener.isOk(r));
                powerBusy = false;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        powerSleepBtn.setAlpha(1f);
                        powerWakeBtn.setAlpha(1f);
                        focusBtn.setAlpha(1f);
                        launchBtn.setAlpha(1f);
                    }
                });
            }
        }, "projector-launch").start();
    }

    // ================= 投影仪自动对焦：GET /focus =================
    private void projectorFocus() {
        if (powerBusy) return;
        final String ip = getTargetIp();
        if (ip.isEmpty()) {
            showBanner("请先选择投影仪或填写 IP，再控制自动对焦", true);
            return;
        }
        powerBusy = true;
        powerSleepBtn.setAlpha(0.55f);
        powerWakeBtn.setAlpha(0.55f);
        focusBtn.setAlpha(0.55f);
        launchBtn.setAlpha(0.55f);
        showBanner("正在通知投影仪自动对焦…", false);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String body = httpGetString("http://" + ip + ":8767/focus");
                    boolean ok = body != null && body.replace(" ", "").contains("\"ok\":true");
                    if (ok) {
                        runOnUiOnUiThread("已发送自动对焦指令，投影仪正在对焦（约 10–20 秒）", false);
                    } else {
                        String err = "";
                        try { err = new JSONObject(body).optString("error", ""); } catch (Exception ignore) { }
                        runOnUiOnUiThread(focusError(err), true);
                    }
                } catch (Exception e) {
                    runOnUiOnUiThread("无法让投影仪自动对焦：" + friendlyPowerNetError(e), true);
                } finally {
                    powerBusy = false;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            powerSleepBtn.setAlpha(1f);
                            powerWakeBtn.setAlpha(1f);
                            focusBtn.setAlpha(1f);
                            launchBtn.setAlpha(1f);
                        }
                    });
                }
            }
        }, "projector-focus").start();
    }

    private static String focusError(String code) {
        if ("busy_casting".equals(code)) return "投影仪正在投屏，无法自动对焦（请先停止投屏）";
        if ("no_focus_app".equals(code)) return "这台投影仪不支持软件自动对焦（未找到厂商对焦组件）";
        return "投影仪未允许自动对焦" + (code.isEmpty() ? "" : "（" + code + "）");
    }

    // ================= 投影仪端 App 升级：POST /install（推本机 APK） =================
    private void projectorUpgrade() {
        if (installBusy) return;
        final String ip = getTargetIp();
        if (ip.isEmpty()) {
            showBanner("请先选择投影仪或填写 IP，再升级投影仪端", true);
            return;
        }
        installBusy = true;
        upgradeBtn.setAlpha(0.55f);
        showBanner("正在检测投影仪端版本（" + ip + ":8767）…", false);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final String base = "http://" + ip + ":8767";
                    JSONObject o = new JSONObject(httpGetString(base + "/version"));
                    final int recvVer = o.optInt("versionCode", 0);
                    final String recvName = o.optString("versionName", "?");
                    runOnUiThread(new Runnable() {
                        @Override public void run() { recvVerText.setText("接收端 v" + recvName); }
                    });
                    int myVer = getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
                    if (recvVer >= myVer) {
                        runOnUiOnUiThread("投影仪端已是最新（v" + recvName + "）", false);
                        return;
                    }
                    runOnUiOnUiThread("正在把本机 v" + versionName() + " 推给投影仪（" + (apkSize() / 1024) + " KB）…", false);
                    byte[] apk = readFile(new File(getApplicationInfo().sourceDir));
                    String resp = httpPostBytes(base + "/install", apk);
                    JSONObject r = new JSONObject(resp);
                    if (r.optBoolean("ok", false)) {
                        runOnUiOnUiThread("已推送给投影仪，请在投影仪上确认安装", false);
                    } else {
                        runOnUiOnUiThread("投影仪端升级失败：" + installError(r.optString("error", "")), true);
                    }
                } catch (Exception e) {
                    runOnUiOnUiThread("无法升级投影仪端：" + friendlyPowerNetError(e)
                            + "（投影仪需已安装 Beamling 接收端并在线）", true);
                } finally {
                    installBusy = false;
                    runOnUiThread(new Runnable() {
                        @Override public void run() { upgradeBtn.setAlpha(1f); }
                    });
                }
            }
        }, "projector-install").start();
    }

    private long apkSize() {
        try { return new File(getApplicationInfo().sourceDir).length(); }
        catch (Exception e) { return 0; }
    }

    private static String installError(String code) {
        if ("not_newer".equals(code)) return "投影仪端已是最新或更高版本";
        if ("signature_mismatch".equals(code)) return "签名不一致（两台设备装的是不同密钥的包），需先卸载投影仪端再安装";
        if ("bad_apk".equals(code) || "wrong_package".equals(code)) return "推送的不是 Beamling 安装包";
        if ("bad_length".equals(code) || "incomplete".equals(code) || "read_failed".equals(code)) return "传输中断，请重试";
        if ("install_failed".equals(code)) return "投影仪无法启动安装器";
        return "投影仪拒绝了本次升级" + (code.isEmpty() ? "" : "（" + code + "）");
    }

    private static byte[] readFile(File f) throws IOException {
        java.io.FileInputStream fis = new java.io.FileInputStream(f);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = fis.read(buf)) > 0) bo.write(buf, 0, n);
        fis.close();
        return bo.toByteArray();
    }

    private static String httpPostBytes(String url, byte[] data) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(4000);
        c.setReadTimeout(30000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(data.length);
        c.setRequestProperty("Content-Type", "application/vnd.android.package-archive");
        try {
            java.io.OutputStream os = c.getOutputStream();
            os.write(data);
            os.flush();
            os.close();
            int code = c.getResponseCode();
            InputStream in = code == 200 ? c.getInputStream() : c.getErrorStream();
            if (in == null) throw new IOException("HTTP " + code);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return new String(bo.toByteArray(), "UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private void runOnUiOnUiThread(final String msg, final boolean error) {
        runOnUiThread(new Runnable() {
            @Override public void run() { showBanner(msg, error); }
        });
    }

    private static String httpGetString(String url) throws IOException {
        return new String(httpGetBytes(url), "UTF-8");
    }

    private static byte[] httpGetBytes(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(4000);
        c.setReadTimeout(20000);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return bo.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte x : d) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    @Override
    protected void onDestroy() {
        discovering = false;
        discoverySession++;
        handler.removeCallbacks(ticker);
        if (castPulse != null) castPulse.cancel();
        super.onDestroy();
    }
}
