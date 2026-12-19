package com.beamling.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * v0.12.0：开机 / 应用更新后自动拉起接收端常驻前台服务。
 * 投影仪作为常驻设备，重启后无需人工打开 App：BOOT_COMPLETED → ReceiverService.start()
 * → 服务的看门狗发现 ReceiverActivity 不在，自动拉起接收界面（投影仪上走 KeyDaemon 8768 am start）。
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "BeamlingBoot";

    @Override
    public void onReceive(Context context, Intent intent) {
        String a = intent == null ? null : intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(a)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)
                || "android.intent.action.QUICKBOOT_POWERON".equals(a)) {
            Log.i(TAG, "boot event: " + a);
            ReceiverService.start(context);
        }
    }
}