package com.beamling.app;

import android.app.admin.DeviceAdminReceiver;

/**
 * 设备管理组件：仅在用户（或 adb）显式激活后才生效。
 * 激活后接收端 HTTP 8767 的 /sleep 可调用 DevicePolicyManager.lockNow() 让设备进入系统休眠/待机
 * （在厂商支持「轻休眠」的投影仪上，休眠会保留 Wi-Fi，配合本应用实现局域网待机与投屏自动唤醒）。
 */
public class BeamlingAdminReceiver extends DeviceAdminReceiver {
}
