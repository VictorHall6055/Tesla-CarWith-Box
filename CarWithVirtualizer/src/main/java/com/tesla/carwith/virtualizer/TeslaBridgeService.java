package com.tesla.carwith.virtualizer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import com.tesla.carwith.BridgeServer;

import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Tesla CarWith Virtual HeadUnit Background Service v5.3.11.2
 * 保持虚拟车机服务端与投屏串流引擎常驻后台，支持完全脱离 KSU 运行。
 */
public class TeslaBridgeService extends Service {
    private static final String CHANNEL_ID = "tesla_carwith_service";
    private static final int NOTIF_ID = 530;
    private static volatile boolean sRunning = false;
    private PowerManager.WakeLock mWakeLock;
    private BroadcastReceiver mNetworkReceiver;

    public static boolean isRunning() {
        return sRunning;
    }

    private static boolean isPortInUse(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // 必须最先 startForeground，否则 Android 14/15 会抛 FGS 超时把进程杀掉
        try {
            createNotificationChannel();
        } catch (Throwable ignored) {}
        try {
            Notification.Builder nb;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nb = new Notification.Builder(this, CHANNEL_ID);
            } else {
                nb = new Notification.Builder(this);
            }
            nb.setContentTitle("Tesla CarWith")
               .setContentText("服务运行中")
               .setSmallIcon(android.R.drawable.ic_menu_directions)
               .setOngoing(true);
            Notification n = nb.build();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    startForeground(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
                } catch (Throwable t) {
                    startForeground(NOTIF_ID, n);
                }
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable t) {
            try {
                startForeground(NOTIF_ID, new Notification.Builder(this).setContentTitle("Tesla CarWith").setSmallIcon(android.R.drawable.ic_menu_directions).build());
            } catch (Throwable ignored) {}
        }

        // 其余初始化全部延后到后台线程，绝不阻塞 startForeground
        new Thread(() -> {
            try { onCreateHeavy(); } catch (Throwable t) {
                android.util.Log.e("TeslaBridgeService", "init", t);
            }
        }, "TBS-Init").start();
    }

    private void onCreateHeavy() {
        try { com.tesla.carwith.BridgeServer.startTinyCapFallback(); } catch (Throwable ignored) {}

        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TeslaCarWith:BridgeWakeLock");
                mWakeLock.acquire(12 * 60 * 60 * 1000L); // 12 hours
            }
        } catch (Throwable ignored) {}

        // 释放 WebUI 静态文件到公共临时目录供所有进程与外部浏览器访问
        extractWebroot();

        // 自动获取 Wi-Fi 组播锁 (支持局域网 LLMNR / mDNS 免手动配置域名解析)
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                android.net.wifi.WifiManager.MulticastLock lock = wm.createMulticastLock("TeslaBridgeMulticast");
                lock.setReferenceCounted(true);
                lock.acquire();
            }
        } catch (Throwable ignored) {}

        // 启动热点与防火墙常驻守护并由 RootController 统一注入 iptables 规则
        com.tesla.carwith.RootController.applyFirewallRulesAsync(this);
        BridgeServer.startHotspotWatchdog(this);

        // 动态注册广播接收器：监听热点开启状态与防火墙重载请求
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction("android.net.wifi.WIFI_AP_STATE_CHANGED");
            filter.addAction("android.net.conn.CONNECTIVITY_CHANGE");
            filter.addAction("com.tesla.carwith.APPLY_FIREWALL");
            filter.addAction("com.tesla.carwith.BT_PROMPT_IGNORE");
            mNetworkReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    String action = intent.getAction();
                    if ("android.net.wifi.WIFI_AP_STATE_CHANGED".equals(action)) {
                        int state = intent.getIntExtra("wifi_state", -1);
                        if (state == 13) { // WIFI_AP_STATE_ENABLED
                            android.util.Log.i("TeslaBridgeService", "[Hotspot] AP enabled, scheduling delayed refresh for dynamic IPs...");
                            new Thread(() -> {
                                try { Thread.sleep(3000); } catch (Throwable ignored) {}
                                com.tesla.carwith.RootController.resetRootState();
                                com.tesla.carwith.RootController.applyFirewallRulesAsync(context);
                            }).start();
                        }
                    } else if ("com.tesla.carwith.APPLY_FIREWALL".equals(action)) {
                        com.tesla.carwith.RootController.applyFirewallRulesAsync(context);
                    } else if ("com.tesla.carwith.BT_PROMPT_IGNORE".equals(action)) {
                        try {
                            NotificationManager nm2 = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
                            if (nm2 != null) nm2.cancel(210);
                        } catch (Throwable ignored) {}
                    }
                }
            };
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mNetworkReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(mNetworkReceiver, filter);
            }
        } catch (Throwable ignored) {}

        // 优先唤起 com.miui.carlink 宿主进程 (在 platform_app 内部获得完整帧缓冲捕获与车机通讯特权)
        try {
            Intent it = new Intent();
            it.setClassName("com.miui.carlink", "com.carwith.launcher.settings.phone.UCarConnectInfoActivity");
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Throwable ignored) {}

        // 延迟检测：若宿主未启动 BridgeServer 则在当前服务内启动兜底
        checkAndStartBridge();

        sRunning = true;

        // 触控注入服务：carlink 进程无 root/INJECT_EVENTS，由 APP 进程 root input 执行
        startTouchSocket();

        // 心跳：连接状态变化时刷新通知（MIUI 横幅才显示断开按钮）
        new Thread(() -> {
            boolean lastConnected = false;
            while (sRunning) {
                try {
                    Thread.sleep(3000);
                    boolean c = BridgeServer.isCarwithConnected();
                    if (c != lastConnected) {
                        lastConnected = c;
                        refreshNotification();
                    }
                } catch (Throwable ignored) {}
            }
        }, "NotifHeartbeat").start();
    }

    private void extractWebroot() {
        try {
            java.io.File wrDir = new java.io.File("/data/local/tmp/webroot");
            wrDir.mkdirs();
            wrDir.setReadable(true, false);
            wrDir.setWritable(true, false);
            wrDir.setExecutable(true, false);
            extractAssetTo("webroot/index.html", new java.io.File(wrDir, "index.html"));
            extractAssetTo("webroot/tesla.html", new java.io.File(wrDir, "tesla.html"));
            extractAssetTo("webroot/sponsor_qr.png", new java.io.File(wrDir, "sponsor_qr.png"));
        } catch (Throwable ignored) {}
    }

    private void extractAssetTo(String assetPath, java.io.File outFile) {
        try (java.io.InputStream in = getAssets().open(assetPath);
             java.io.FileOutputStream out = new java.io.FileOutputStream(outFile)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            outFile.setReadable(true, false);
            outFile.setWritable(true, false);
        } catch (Throwable ignored) {}
    }

    private void checkAndStartBridge() {
        new Thread(() -> {
            try {
                Thread.sleep(8000);
            } catch (InterruptedException ignored) {}

            if (isPortInUse(8080)) {
                android.util.Log.i("TeslaBridgeService", "[Supervisor] Port 8080 is active (BridgeServer running in host com.miui.carlink), supervisor mode standby.");
                return;
            }

            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) {
                try {
                    for (android.app.ActivityManager.RunningAppProcessInfo proc : am.getRunningAppProcesses()) {
                        if ("com.miui.carlink".equals(proc.processName)) {
                            android.util.Log.i("TeslaBridgeService", "[Supervisor] com.miui.carlink process is alive, deferring to host for BridgeServer.");
                            return;
                        }
                    }
                } catch (Throwable ignored) {}
            }

            if (!BridgeServer.isRunning() && !isPortInUse(8080)) {
                android.util.Log.i("TeslaBridgeService", "[Supervisor] Host not running and port 8080 inactive, starting local BridgeServer fallback...");
                BridgeServer.start(TeslaBridgeService.this, 8080);
            }
        }).start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            // 二次保险：确保 FGS 已声明
            startForeground(NOTIF_ID, buildNotification());
        } catch (Throwable ignored) {}
        try {
            if (intent != null && ACTION_STOP_BRIDGE.equals(intent.getAction())) {
                android.util.Log.i("TeslaBridgeService", "[Takeover] Releasing fallback BridgeServer for com.miui.carlink");
                try { BridgeServer.stop(); } catch (Throwable ignored) {}
                stopSelf();
                return START_NOT_STICKY;
            }
            if (intent != null && ACTION_DISCONNECT.equals(intent.getAction())) {
                android.util.Log.i("TeslaBridgeService", "[Notif] Disconnect action tapped");
                try {
                    Intent off = new Intent("com.tesla.carwith.DISCONNECT");
                    off.setPackage("com.miui.carlink");
                    sendBroadcast(off);
                } catch (Throwable ignored) {}
                try {
                    Intent off2 = new Intent("com.miui.carlink.action.DISCONNECT_CAST_ACTION");
                    off2.setPackage("com.miui.carlink");
                    sendBroadcast(off2);
                } catch (Throwable ignored) {}
                try { BridgeServer.disconnect(); } catch (Throwable ignored) {}
                refreshNotification();
                return START_STICKY;
            }
        } catch (Throwable ignored) {}
        if (!sRunning) {
            sRunning = true;
            checkAndStartBridge();
        }
        refreshNotification();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        sRunning = false;
        BridgeServer.stop();
        if (mNetworkReceiver != null) {
            try {
                unregisterReceiver(mNetworkReceiver);
            } catch (Throwable ignored) {}
            mNetworkReceiver = null;
        }
        if (mWakeLock != null && mWakeLock.isHeld()) {
            try {
                mWakeLock.release();
            } catch (Throwable ignored) {}
        }
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static final int TOUCH_PORT = 20246;
    public static final String ACTION_STOP_BRIDGE = "com.tesla.carwith.STOP_BRIDGE";

    private synchronized void ensureTouchInject() {
        if (sInjectProc != null && sInjectOut != null) {
            try { sInjectProc.exitValue(); } catch (IllegalThreadStateException e) { return; } catch (Throwable t) {}
        }
        try {
            // 必须用应用私有目录：/data/local/tmp/ti.dex 可能被 root 占用导致 EACCES
            java.io.File dex = new java.io.File(getFilesDir(), "ti.dex");
            if (true) { // always refresh ti.dex from APK assets
                try (java.io.InputStream in = getAssets().open("ti.dex");
                     java.io.OutputStream os = new java.io.FileOutputStream(dex)) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                }
                dex.setReadable(true, false);
                dex.setWritable(true, false);
                dex.setExecutable(false, false);
            }
            String dexPath = dex.getAbsolutePath();
            String[] cmd = new String[] {
                "su", "/system/bin/su", "/data/adb/ksu/bin/su", "/data/adb/ap/bin/su"
            };
            java.lang.Process sh0 = null;
            for (String c : cmd) {
                try { sh0 = Runtime.getRuntime().exec(new String[]{c}); break; } catch (Throwable ignored) {}
            }
            if (sh0 == null) return;
            final java.lang.Process sh = sh0;
            java.io.OutputStream os = sh.getOutputStream();
            os.write(("app_process -Djava.class.path=" + dexPath + " /system/bin TouchInject\n").getBytes());
            os.flush();
            sInjectProc = sh;
            sInjectOut = os;
            android.util.Log.i("TeslaBridgeService", "[TouchInject] started via app_process");
            new Thread(() -> {
                try {
                    byte[] b = new byte[256];
                    while (sh.getInputStream().read(b) > 0) {}
                } catch (Throwable ignored) {}
            }, "TIS").start();
            new Thread(() -> {
                try {
                    byte[] b = new byte[256];
                    while (sh.getErrorStream().read(b) > 0) {}
                } catch (Throwable ignored) {}
            }, "TIE").start();
        } catch (Throwable t) {
            android.util.Log.e("TeslaBridgeService", "[TouchInject] start fail", t);
        }
    }

    private void injectLine(String line) {
        // 单线程串行，避免 DOWN/MOVE/UP 并发乱序
        sInjectExec.execute(() -> {
            synchronized (sInjectLock) {
                try {
                    ensureTouchInject();
                    if (sInjectOut != null) {
                        sInjectOut.write((line + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        sInjectOut.flush();
                        return;
                    }
                } catch (Throwable t) {
                    sInjectProc = null; sInjectOut = null;
                }
                suExec(line);
            }
        });
    }

    private void startTouchSocket() {
        ensureTouchInject();
        new Thread(() -> {
            java.net.ServerSocket ss = null;
            try {
                ss = new java.net.ServerSocket(TOUCH_PORT, 8, java.net.InetAddress.getByName("127.0.0.1"));
                android.util.Log.i("TeslaBridgeService", "[TouchSocket] listening 127.0.0.1:" + TOUCH_PORT);
                while (sRunning) {
                    try {
                        java.net.Socket c = ss.accept();
                        new Thread(() -> handleTouchClient(c)).start();
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable t) {
                android.util.Log.e("TeslaBridgeService", "[TouchSocket] " + t);
            } finally {
                try { if (ss != null) ss.close(); } catch (Throwable ignored) {}
            }
        }, "TouchSocket").start();
    }

    private static final Object sInjectLock = new Object();
    private static final java.util.concurrent.ExecutorService sInjectExec =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static java.lang.Process sInjectProc = null;
    private static java.io.OutputStream sInjectOut = null;
    private static java.lang.Process sSuProc = null;
    private static java.io.OutputStream sSuOut = null;

    /** 常驻 root shell，避免每次触控都 fork su（否则地图拖动会卡几秒） */
    private static synchronized boolean ensureSu() {
        if (sSuProc != null && sSuOut != null) {
            try {
                sSuProc.exitValue();
            } catch (IllegalThreadStateException alive) {
                return true;
            } catch (Throwable t) {
                sSuProc = null; sSuOut = null;
            }
        }
        try {
            String[] candidates = new String[] {
                "su", "/system/bin/su", "/system/xbin/su",
                "/data/adb/ksu/bin/su", "/data/adb/ap/bin/su", "/data/adb/magisk/su"
            };
            for (String c : candidates) {
                try {
                    java.lang.Process p = Runtime.getRuntime().exec(new String[]{c});
                    java.io.OutputStream os = p.getOutputStream();
                    os.write("id\n".getBytes());
                    os.flush();
                    sSuProc = p;
                    sSuOut = os;
                    android.util.Log.i("TeslaBridgeService", "[TouchSu] persistent shell via " + c);
                    // 丢弃输出，避免管道堵死
                    new Thread(() -> {
                        try {
                            java.io.InputStream is = p.getInputStream();
                            byte[] buf = new byte[256];
                            while (is.read(buf) > 0) {}
                        } catch (Throwable ignored) {}
                    }, "SuStdout").start();
                    new Thread(() -> {
                        try {
                            java.io.InputStream es = p.getErrorStream();
                            byte[] buf = new byte[256];
                            while (es.read(buf) > 0) {}
                        } catch (Throwable ignored) {}
                    }, "SuStderr").start();
                    return true;
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            android.util.Log.e("TeslaBridgeService", "[TouchSu] " + t);
        }
        return false;
    }

    private static synchronized void suExec(String cmd) {
        try {
            if (!ensureSu()) {
                com.tesla.carwith.RootController.execSu(cmd);
                return;
            }
            sSuOut.write((cmd + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            sSuOut.flush();
        } catch (Throwable t) {
            sSuProc = null; sSuOut = null;
            try { com.tesla.carwith.RootController.execSu(cmd); } catch (Throwable ignored) {}
        }
    }

    private void handleTouchClient(java.net.Socket c) {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                // 支持一行多命令，用 ;; 分隔（双指并行）
                if (line.startsWith("DID") || line.startsWith("DOWN") || line.startsWith("MOVE")
                        || line.startsWith("UP") || line.startsWith("TAP") || line.startsWith("P2")) {
                    injectLine(line);
                } else if (line.contains(";;")) {
                    for (String part : line.split(";;")) {
                        String cmd = part.trim();
                        if (!cmd.isEmpty()) {
                            if (cmd.startsWith("DID") || cmd.startsWith("DOWN") || cmd.startsWith("MOVE")
                                    || cmd.startsWith("UP") || cmd.startsWith("TAP") || cmd.startsWith("P2")) {
                                injectLine(cmd);
                            } else {
                                suExec(cmd);
                            }
                        }
                    }
                } else {
                    suExec(line);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { c.close(); } catch (Throwable ignored) {}
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Tesla CarWith 投屏串流服务",
                NotificationManager.IMPORTANCE_DEFAULT
            );
            channel.setDescription("保持虚拟车机服务在后台稳定运行");
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification() {
        Intent notifyIntent = new Intent(this, MainActivity.class);
        notifyIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(
            this, 0, notifyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0)
        );

        // 断开按钮：结束 CarWith 与虚拟车机的连接
        Intent disconnectIntent = new Intent(this, TeslaBridgeService.class);
        disconnectIntent.setAction(ACTION_DISCONNECT);
        PendingIntent disconnectPi = PendingIntent.getService(
            this, 1, disconnectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0)
        );

        boolean connected = BridgeServer.isCarwithConnected();
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }

        // MIUI 对常驻通知会折叠 Action，必须用 BigTextStyle 展开并保证图标可见
        builder.setContentTitle(connected ? "CarWith 虚拟车机 · 已连接" : "Tesla CarWith Box v5.3.11.2")
               .setContentText(connected
                       ? "车机已连接 · http://t.carwith.com · 点右侧按钮断开"
                       : "虚拟车机服务运行中 (http://t.carwith.com)")
               .setSmallIcon(android.R.drawable.ic_menu_directions)
               .setContentIntent(pi)
               .setOnlyAlertOnce(true)
               .setShowWhen(false)
               .setOngoing(true)
               .setStyle(new Notification.BigTextStyle().bigText(connected
                       ? "CarWith 虚拟车机已连接 (http://t.carwith.com)\n点击右侧「断开」可立即断开"
                       : "虚拟车机服务运行中 · http://t.carwith.com"))
               .addAction(new Notification.Action.Builder(
                       android.R.drawable.ic_menu_close_clear_cancel,
                       "断开",
                       disconnectPi).build());

        try {
            int layoutId = getResources().getIdentifier("notif_connected", "layout", getPackageName());
            if (layoutId == 0) throw new IllegalStateException("layout not found");
            android.widget.RemoteViews rv = new android.widget.RemoteViews(getPackageName(), layoutId);
            int idTitle = getResources().getIdentifier("notif_title", "id", getPackageName());
            int idText = getResources().getIdentifier("notif_text", "id", getPackageName());
            int idBtn = getResources().getIdentifier("notif_btn_disconnect", "id", getPackageName());
            rv.setTextViewText(idTitle, connected ? "CarWith 虚拟车机 · 已连接" : "Tesla CarWith Box v5.3.11.2");
            rv.setTextViewText(idText, connected
                    ? "http://t.carwith.com · 点右侧按钮断开"
                    : "虚拟车机服务运行中 (http://t.carwith.com)");
            rv.setOnClickPendingIntent(idBtn, disconnectPi);
            if (connected) {
                rv.setViewVisibility(idBtn, android.view.View.VISIBLE);
            } else {
                rv.setViewVisibility(idBtn, android.view.View.VISIBLE);
            }
            builder.setCustomContentView(rv);
            builder.setCustomBigContentView(rv);
        } catch (Throwable t) {
            android.util.Log.e("TeslaBridgeService", "RemoteViews fallback: " + t.getMessage());
        }

        return builder.build();
    }

    private void refreshNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotification());
            }
        } catch (Throwable ignored) {}
    }

    public static final String ACTION_DISCONNECT = "com.tesla.carwith.ACTION_DISCONNECT";
}
