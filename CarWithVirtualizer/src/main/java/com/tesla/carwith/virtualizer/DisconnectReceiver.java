package com.tesla.carwith.virtualizer;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 通知栏断开：必须是稳定 BroadcastReceiver，避免 Service/Activity 启动失败 */
public class DisconnectReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            android.util.Log.i("DisconnectReceiver", "disconnect requested");
            // 轻量断开：只停投屏/恢复待机，绝不杀掉 HTTP/DNS 宿主
            try { com.tesla.carwith.BridgeServer.lightDisconnect(); } catch (Throwable ignored) {}
            try { com.tesla.carwith.virtualizer.HookEntry.stopPixelCopyCapture(); } catch (Throwable ignored) {}
            try {
                Intent off = new Intent("com.miui.carlink.action.DISCONNECT_CAST_ACTION");
                off.setPackage("com.miui.carlink");
                context.sendBroadcast(off);
            } catch (Throwable ignored) {}
            try {
                Intent off2 = new Intent("com.tesla.carwith.DISCONNECT");
                off2.setPackage("com.miui.carlink");
                context.sendBroadcast(off2);
            } catch (Throwable ignored) {}
            try {
                Intent svc = new Intent(context, TeslaBridgeService.class);
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(svc);
                } else {
                    context.startService(svc);
                }
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }
}
