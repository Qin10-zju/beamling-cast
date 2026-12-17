package com.beamling.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** 入口：品牌启动页，选择本机角色（投影仪接收端 / 手机发送端） */
public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Ui.BG);

        FrameLayout root = new FrameLayout(this);
        root.addView(new BackdropView(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setBackgroundColor(Color.TRANSPARENT);

        LinearLayout content = Ui.col(this);
        int padH = Ui.dp(this, 26);
        content.setPadding(padH, Ui.dp(this, 44), padH, Ui.dp(this, 28));

        // 品牌头
        LinearLayout brand = Ui.row(this);
        TextView logo = Ui.text(this, "B", 24, Color.WHITE, Ui.W_BOLD);
        logo.setGravity(Gravity.CENTER);
        logo.setBackground(Ui.gradient(this, Ui.ACCENT, Ui.ACCENT2, 14));
        brand.addView(logo, new LinearLayout.LayoutParams(Ui.dp(this, 46), Ui.dp(this, 46)));
        LinearLayout bt = Ui.col(this);
        LinearLayout.LayoutParams btlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        btlp.leftMargin = Ui.dp(this, 13);
        TextView bn = Ui.text(this, "Beamling", 25, Ui.TEXT, Ui.W_BOLD);
        bn.setLetterSpacing(0.02f);
        bt.addView(bn);
        bt.addView(Ui.text(this, "无线投屏 · 局域网直连", 12.5f, Ui.SUB, Ui.W_REG), Ui.mt(this, 4));
        brand.addView(bt, btlp);
        content.addView(brand);

        // Hero 文案
        TextView title = Ui.text(this, "把手机或电脑的屏幕\n投到眼前这块大屏", 27, Ui.TEXT, Ui.W_BOLD);
        title.setLineSpacing(Ui.dp(this, 6), 1f);
        content.addView(title, Ui.mt(this, 30));
        TextView sub = Ui.text(this, "开源免费 · 无时长限制 · 视频声音同步 · 全程只在你家局域网", 13, Ui.SUB, Ui.W_REG);
        content.addView(sub, Ui.mt(this, 10));

        // 角色卡
        content.addView(roleCard(
                "收", "作为接收端（投影仪 / 电视）",
                "在这台设备上等待投屏：显示 4 位投屏码，手机或电脑输入即可连接。",
                "打开接收端", Ui.ACCENT, Ui.ACCENT2,
                ReceiverActivity.class), Ui.mt(this, 28));

        content.addView(roleCard(
                "发", "作为发送端（手机 / 平板）",
                "自动发现同一 WiFi 下的投影仪，输入投屏码、选择画质，一键开始投屏。",
                "打开发送端", Ui.CYAN, Ui.ACCENT,
                SenderActivity.class), Ui.mt(this, 14));

        // 特性三连
        LinearLayout feats = Ui.row(this);
        feats.addView(feature("直连", "P2P 局域网，不经服务器"), Ui.lpWeight(0, 1f));
        LinearLayout.LayoutParams flp = Ui.lpWeight(0, 1f);
        flp.leftMargin = Ui.dp(this, 10);
        feats.addView(feature("同步", "音画按时间戳对齐"), flp);
        LinearLayout.LayoutParams flp2 = Ui.lpWeight(0, 1f);
        flp2.leftMargin = Ui.dp(this, 10);
        feats.addView(feature("自更新", "从投影仪一键升级"), flp2);
        content.addView(feats, Ui.mt(this, 24));

        String ver = "";
        try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignore) { }
        TextView foot = Ui.text(this, "Beamling v" + ver + " · 不采集、不上传任何数据", 11.5f, 0xFF4B5A70, Ui.W_REG);
        foot.setGravity(Gravity.CENTER);
        content.addView(foot, Ui.mt(this, 24));

        sv.addView(content);
        root.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    private View feature(String head, String desc) {
        LinearLayout c = Ui.col(this);
        c.setBackground(Ui.roundStroke(this, 0x99101725, 16, 1, Ui.STROKE_SOFT));
        int p = Ui.dp(this, 13);
        c.setPadding(p, p, p, p);
        c.addView(Ui.text(this, head, 13.5f, 0xFFBBD3FF, Ui.W_BOLD));
        c.addView(Ui.text(this, desc, 11, Ui.SUB, Ui.W_REG), Ui.mt(this, 5));
        return c;
    }

    private View roleCard(String glyph, String title, String desc, String action,
                          int c1, int c2, final Class<?> target) {
        LinearLayout card = Ui.col(this);
        int p = Ui.dp(this, 18);
        card.setPadding(p, p, p, p);
        Drawable normal = Ui.roundStroke(this, Ui.CARD_TOP, 20, 1, Ui.STROKE_SOFT);
        Drawable focused = Ui.roundStroke(this, 0xFF172A4A, 20, 2, Ui.ACCENT);
        card.setBackground(Ui.focusable(normal, focused));
        card.setClickable(true);
        card.setFocusable(true);
        card.setElevation(Ui.dp(this, 2));

        LinearLayout top = Ui.row(this);
        TextView icon = Ui.text(this, glyph, 18, Color.WHITE, Ui.W_BOLD);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(Ui.gradient(this, c1, c2, 12));
        top.addView(icon, new LinearLayout.LayoutParams(Ui.dp(this, 42), Ui.dp(this, 42)));
        LinearLayout texts = Ui.col(this);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = Ui.dp(this, 13);
        texts.addView(Ui.text(this, title, 17, Ui.TEXT, Ui.W_BOLD));
        texts.addView(Ui.text(this, desc, 12, Ui.SUB, Ui.W_REG), Ui.mt(this, 4));
        top.addView(texts, tlp);
        card.addView(top);

        LinearLayout bottom = Ui.row(this);
        bottom.addView(new View(this), Ui.lpWeight(0, 1f));
        TextView act = Ui.text(this, action + "  ›", 13.5f, 0xFF9DBBFF, Ui.W_MED);
        bottom.addView(act);
        card.addView(bottom, Ui.mt(this, 14));

        card.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, target));
            }
        });
        return card;
    }
}
