package com.beamling.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

/**
 * 发送端通知栏快捷卡片（v0.13.0）：
 *  - 未投屏但 App 退到后台时：发一条低优先级常驻通知（非前台服务，进程被杀后卡片仍在，点击可冷启动 App）；
 *    点击卡片回到发送页；「打开遥控器」动作带着 EXTRA_OPEN_REMOTE 回到发送页并自动弹出遥控面板。
 *  - 投屏中由 CastService 的前台通知承接（同样带「遥控」动作）；进入投屏/回到前台时撤掉本卡片。
 */
final class SenderNotify {
    static final String CHANNEL_ID = "beamling_quick";
    static final int NOTIF_ID = 2;
    static final String EXTRA_OPEN_REMOTE = "open_remote";

    private SenderNotify() { }

    private static int piFlags() {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return flags;
    }

    /** 回到发送页（SINGLE_TOP + CLEAR_TOP：若上方悬着遥控面板则一并收起，回到干净的发送页） */
    static Intent openAppIntent(Context ctx) {
        Intent i = new Intent(ctx, SenderActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return i;
    }

    /** 回到发送页并自动打开遥控面板 */
    static Intent openRemoteIntent(Context ctx) {
        Intent i = openAppIntent(ctx);
        i.putExtra(EXTRA_OPEN_REMOTE, true);
        return i;
    }

    static PendingIntent openAppPI(Context ctx) {
        return PendingIntent.getActivity(ctx, 11, openAppIntent(ctx), piFlags());
    }

    static PendingIntent openRemotePI(Context ctx) {
        return PendingIntent.getActivity(ctx, 12, openRemoteIntent(ctx), piFlags());
    }

    private static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Beamling 快捷入口", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        ch.setSound(null, null);
        ch.enableVibration(false);
        ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        nm.createNotificationChannel(ch);
    }

    static Notification buildIdle(Context ctx) {
        ensureChannel(ctx);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(ctx, CHANNEL_ID);
        else b = new Notification.Builder(ctx);
        b.setContentTitle("Beamling 待命中")
                .setContentText("点击回到应用 · 可打开遥控器")
                .setSmallIcon(R.drawable.ic_stat_cast)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(openAppPI(ctx))
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_dialog_dialer, "打开遥控器", openRemotePI(ctx)).build());
        return b.build();
    }

    static void showIdle(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != PackageManager.PERMISSION_GRANTED) return;
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            nm.notify(NOTIF_ID, buildIdle(ctx));
        } catch (Throwable ignore) { }
    }

    static void hideIdle(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Throwable ignore) { }
    }
}