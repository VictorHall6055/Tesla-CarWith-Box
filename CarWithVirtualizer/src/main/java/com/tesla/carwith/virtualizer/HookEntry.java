package com.tesla.carwith.virtualizer;

import android.app.Activity;
import android.app.Application;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.usb.UsbAccessory;
import android.hardware.usb.UsbManager;
import android.media.ImageReader;
import android.media.AudioManager;
import android.media.AudioTrack;
import java.nio.ByteBuffer;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import android.net.wifi.WifiManager;
import android.view.Display;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.WindowManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import com.tesla.carwith.BridgeServer;

/**
 * Tesla CarWith Virtualizer v5.3.11.2
 * 纯原生 ICCOA 车机虚拟化与自适应流转模块：
 * - 拦截 UsbManager 实现虚拟 AOA 有线通道 (127.0.0.1:20245)
 * - 全局安全注入 UsbAccessory 防止 Intent extra 丢失
 * - 突破 MultiDex 延迟挂钩 ClientKeyNegotiator、CarlinkService、AOAPreambleParser(q9.e)、CloudControlMgr(m9.a)
 * - 阻止 CastingActivity 在切换后台或弹窗遮挡时过早断开 (onStop -> U1)
 * - 移除受保护广播调用，解决 SecurityException (Permission Denial)
 * - 澎湃OS4系统级声音流转（全双工免重启即时切换）+ 车载蓝牙/网页音频双通道自适应
 */
public class HookEntry implements IXposedHookLoadPackage {
    private static final String TAG = "CarWithVirtualizer";
    public static final String VERSION = "5.3.11.2";
    public static final int VERSION_CODE = 53112;
    public static final String VIRTUAL_MAC = "00:11:22:33:44:55";
    public static final String DEFAULT_VEHICLE_NAME = "虚拟车机 (CarWith)";
    private static final String DATA_DIR = "/data/adb/tesla_box";

    public static volatile boolean sExplicitDisconnecting = false;
    private static volatile java.lang.ref.WeakReference<Activity> sCastingActivityRef = null;
    public static volatile VirtualDisplay sCurrentVirtualDisplay = null;
    public static volatile Context sAppContext = null;

    // Zero-allocation reusable buffers for VirtualDisplayCapture
    private static volatile Bitmap sReusableBitmap = null;
    private static volatile Bitmap sReusablePaddedBitmap = null;
    private static volatile Canvas sReusableCanvas = null;
    private static volatile Rect sSrcRect = null;
    private static volatile Rect sDstRect = null;
    private static final ByteArrayOutputStream sReusableBaos = new ByteArrayOutputStream(256 * 1024);
    private static final AtomicBoolean sIsEncoding = new AtomicBoolean(false);
    private static volatile long sLastFrameTime = 0;
    private static volatile long sLastTriggerTime = 0;

    private static volatile boolean sVirtualDisplayActive = false;
    private static volatile boolean sVirtualAudioSelected = false;
    private static volatile long sAudioModeCacheTime = 0;
    private static final java.util.List<java.lang.ref.WeakReference<BroadcastReceiver>> sSystemUiBtReceivers = new java.util.concurrent.CopyOnWriteArrayList<>();

    
    public static boolean isCarwithConnectedLive() {
        if (checkVirtualDisplayExists()) {
            sVirtualDisplayActive = true;
            return true;
        }
        try {
            if (com.tesla.carwith.BridgeServer.isCarwithConnected()) return true;
        } catch (Throwable ignored) {}
        try {
            File f = new File("/data/local/tmp/carwith_connected");
            if (f.exists() && f.canRead()) {
                try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                    String line = r.readLine();
                    if (line != null && line.trim().equals("1")) return true;
                    if (line != null && line.trim().equals("0")) {
                        sVirtualDisplayActive = false;
                        return false;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return sVirtualDisplayActive;
    }
public static boolean isCastingActive() {
        if (sVirtualDisplayActive) return true;
        if (sCastingActivityRef != null) {
            Activity act = sCastingActivityRef.get();
            if (act != null && !act.isFinishing()) {
                if (Build.VERSION.SDK_INT >= 17) {
                    if (!act.isDestroyed()) return true;
                } else {
                    return true;
                }
            }
        }
        try {
            if (BridgeServer.isCarwithConnected()) return true;
        } catch (Throwable ignored) {}
        if (checkVirtualDisplayExists()) {
            sVirtualDisplayActive = true;
            return true;
        }
        return false;
    }

    private static boolean checkVirtualDisplayExists() {
        try {
            Context ctx = null;
            if (sCastingActivityRef != null) {
                ctx = sCastingActivityRef.get();
            }
            if (ctx == null) {
                try {
                    Class<?> atClass = Class.forName("android.app.ActivityThread");
                    Method currentAppMethod = atClass.getMethod("currentApplication");
                    ctx = (Context) currentAppMethod.invoke(null);
                } catch (Throwable ignored) {}
            }
            if (ctx != null) {
                DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
                if (dm != null) {
                    Display[] displays = dm.getDisplays();
                    for (Display d : displays) {
                        if (d.getDisplayId() != Display.DEFAULT_DISPLAY) {
                            String name = d.getName();
                            if (name != null && (name.contains("carlink") || name.contains("Carlink") || 
                                name.contains("CarWith") || name.contains("VirtualDisplay") || name.contains("ICCOA"))) {
                                return true;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean isTargetDevice(BluetoothDevice dev, String targetMac) {
        if (dev == null) return false;
        String devMac = dev.getAddress() != null ? dev.getAddress().trim().toLowerCase() : "";
        if (VIRTUAL_MAC.equalsIgnoreCase(devMac)) return false; // Virtual device is synthetic, never the physical car target
        String devName = dev.getName() != null ? dev.getName().trim().toLowerCase() : "";
        String devAlias = "";
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                devAlias = dev.getAlias() != null ? dev.getAlias().trim().toLowerCase() : "";
            }
        } catch (Throwable ignored) {}

        if (targetMac != null && !targetMac.trim().isEmpty()) {
            String cleanTarget = targetMac.trim().toLowerCase();
            return devMac.equals(cleanTarget) || devMac.contains(cleanTarget) ||
                   devName.contains(cleanTarget) || devAlias.contains(cleanTarget);
        }

        // When no specific MAC is configured, ONLY match Tesla or CarWith explicit vehicle identifiers
        return devName.contains("tesla") || devAlias.contains("tesla") ||
               devName.contains("model 3") || devAlias.contains("model 3") ||
               devName.contains("model y") || devAlias.contains("model y") ||
               devName.contains("model s") || devAlias.contains("model s") ||
               devName.contains("model x") || devAlias.contains("model x") ||
               devName.contains("carwith") || devAlias.contains("carwith");
    }

    public static BluetoothDevice findActiveOrTargetBtDevice(BluetoothAdapter adapter) {
        if (adapter == null) return null;
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                String targetMac = getTargetBtMac();
                for (BluetoothDevice dev : bonded) {
                    if (dev != null && !VIRTUAL_MAC.equalsIgnoreCase(dev.getAddress())) {
                        if (isTargetDevice(dev, targetMac)) {
                            return dev;
                        }
                    }
                }
                for (BluetoothDevice dev : bonded) {
                    if (dev != null && !VIRTUAL_MAC.equalsIgnoreCase(dev.getAddress())) {
                        return dev;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static volatile boolean sTriggerReceiverRegistered = false;
    private static volatile boolean sMultiDexHooked = false;
    private static volatile boolean sLastBtConnected = false;
    private static volatile boolean sLastApEnabled = false;

    private static volatile String sCachedConnMode = null;
    private static volatile String sCachedAudioMode = null;
    private static volatile String sCachedTargetBt = null;
    private static volatile String sCachedVehicleName = null;

    public static void log(String msg) {
        android.util.Log.i(TAG, msg);
        try {
            XposedBridge.log(msg);
        } catch (Throwable ignored) {}
    }

    public static void log(Throwable t) {
        android.util.Log.e(TAG, "Hook error", t);
        try {
            XposedBridge.log(t);
        } catch (Throwable ignored) {}
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        try {
            handleLoadPackageInner(lpparam);
        } catch (Throwable t) {
            // 绝不能让模块把宿主进程搞崩
            log("[-] handleLoadPackage guard: " + t.getMessage());
        }
    }

    private void handleLoadPackageInner(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        // 仅对媒体相关包安装 AudioTrack 钩子，避免全系统 hook 带来触控/性能回归
        String pn = lpparam.packageName != null ? lpparam.packageName : "";
        boolean mediaPkg = pn.contains("player") || pn.contains("music") || pn.contains("video")
                || pn.contains("netease") || pn.contains("qqmusic") || pn.contains("kugou")
                || pn.contains("kuwo") || pn.contains("bili") || pn.contains("youku")
                || pn.contains("qiyi") || pn.contains("aweme") || pn.contains("chrome")
                || pn.contains("audio") || pn.contains("ting") || pn.contains("sound")
                || pn.contains("amap") || pn.contains("autonavi") || pn.contains("baidu.BaiduMap")
                || pn.contains("dragon") || pn.contains("podcast")
                || "com.miui.carlink".equals(pn);
        if (mediaPkg) {
            try {
                hookAudioTrackCapture(lpparam);
            } catch (Throwable ignored) {}
        }

        if ("com.milink.service".equals(lpparam.packageName)) {
            // 绝不注入融合设备中心，严格遵循用户要求只在控制中心声音卡片显示
            return;
        }
        if (!"com.miui.carlink".equals(lpparam.packageName) &&
            !"com.android.systemui".equals(lpparam.packageName) &&
            !"miui.systemui.plugin".equals(lpparam.packageName)) {
            return;
        }

        log("[+] CarWithVirtualizer v" + VERSION + " injected into: " + lpparam.packageName +
            " (" + lpparam.processName + ")");

        // 1. 澎湃OS控制中心声音卡片（QSControlMiPlayDetailContent）专属流转入口
        if ("com.android.systemui".equals(lpparam.packageName) ||
            "miui.systemui.plugin".equals(lpparam.packageName)) {
            hookHyperOsControlCenterSoundCard(lpparam);
            hookSystemUiSoundFlow(lpparam);
            return;
        }

        // 2. 小米车联客户端 (com.miui.carlink) 核心虚拟化
        if ("com.miui.carlink".equals(lpparam.packageName)) {
            // A. 全局 Intent Extra 防丢失兜底
            hookIntentExtras(lpparam);

            // B. 虚拟显示创建与捕获
            hookVirtualDisplayCapture(lpparam);

            // C. 虚拟 USB AOA 配件与 Socket (127.0.0.1:20245)
            hookUsbAoaManager(lpparam);

            // D. 虚拟蓝牙 BLE 发现与热点伪装
            hookBluetoothDiscovery(lpparam);
            hookBluetoothDevice(lpparam);
            hookWifiHotspotBypass(lpparam);

            // E. 自动触发与广播接收
            hookAutoTrigger(lpparam);

            // F. MultiDex 延迟挂钩 (涵盖 classes2.dex ~ classes8.dex)
            hookMultiDexLifecycle(lpparam);

            // G. AudioTrack PCM 实时捕获流转（已在全局入口安装，此处幂等）
        }
    }

    // =========================================================================
    // 配置与状态读取
    // =========================================================================
    public static String getVehicleName() {
        if (sCachedVehicleName != null) return sCachedVehicleName;
        try {
            File f = new File("/data/local/tmp/tesla_vehicle_name");
            if (f.exists()) {
                try (BufferedReader reader = new BufferedReader(new FileReader(f))) {
                    String line = reader.readLine();
                    if (line != null && !line.trim().isEmpty()) {
                        return line.trim();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return DEFAULT_VEHICLE_NAME;
    }

    public static String getConnectionMode() {
        if (sCachedConnMode != null) return sCachedConnMode;
        try {
            File fTmp = new File("/data/local/tmp/tesla_connection_mode");
            if (fTmp.exists()) {
                try (BufferedReader reader = new BufferedReader(new FileReader(fTmp))) {
                    String line = reader.readLine();
                    if (line != null && !line.trim().isEmpty()) {
                        return line.trim().toLowerCase();
                    }
                }
            }
            File f = new File(DATA_DIR + "/connection_mode");
            if (f.exists()) {
                try (BufferedReader reader = new BufferedReader(new FileReader(f))) {
                    String line = reader.readLine();
                    if (line != null && !line.trim().isEmpty()) {
                        return line.trim().toLowerCase();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "usb";
    }

    public static String getAudioMode() {
        long now = SystemClock.elapsedRealtime();
        if (sCachedAudioMode != null && (now - sAudioModeCacheTime < 200)) {
            return sCachedAudioMode;
        }
        Context appCtx = sAppContext;
        if (appCtx == null) {
            try {
                Class<?> atClass = Class.forName("android.app.ActivityThread");
                Method currentAppMethod = atClass.getMethod("currentApplication");
                appCtx = (Context) currentAppMethod.invoke(null);
            } catch (Throwable ignored) {}
        }
        if (appCtx != null) {
            try {
                String sm = android.provider.Settings.Global.getString(appCtx.getContentResolver(), "tesla_audio_mode");
                if (sm != null && !sm.trim().isEmpty()) {
                    String m = sm.trim().toLowerCase();
                    if ("virtual".equals(m)) m = "web";
                    sCachedAudioMode = m;
                    sAudioModeCacheTime = now;
                    return m;
                }
            } catch (Throwable ignored) {}
        }
        try {
            File fTmp = new File("/data/local/tmp/tesla_audio_mode");
            if (fTmp.exists()) {
                try (BufferedReader reader = new BufferedReader(new FileReader(fTmp))) {
                    String line = reader.readLine();
                    if (line != null && !line.trim().isEmpty()) {
                        String m = line.trim().toLowerCase();
                        sCachedAudioMode = m;
                        sAudioModeCacheTime = now;
                        return m;
                    }
                }
            }
            File f = new File(DATA_DIR + "/audio_mode");
            if (f.exists()) {
                try (BufferedReader reader = new BufferedReader(new FileReader(f))) {
                    String line = reader.readLine();
                    if (line != null && !line.trim().isEmpty()) {
                        String m = line.trim().toLowerCase();
                        sCachedAudioMode = m;
                        sAudioModeCacheTime = now;
                        return m;
                    }
                }
            }
        } catch (Throwable ignored) {}
        sCachedAudioMode = "system";
        sAudioModeCacheTime = now;
        return "system";
    }

    /** 分辨率变更：强制重建 ImageReader / 虚拟屏，保证下次连接使用新尺寸 */
    public static void onResolutionChanged(String res) {
        log("[Display] Resolution changed -> " + res + " (forcing surface rebuild)");
        try {
            if (sVirtualImageReader != null) {
                try { sVirtualImageReader.close(); } catch (Throwable ignored) {}
                sVirtualImageReader = null;
            }
        } catch (Throwable ignored) {}
        // 允许 triggerVirtualDisplayConnection 重新走创建流程
        sVirtualDisplayTriggered = false;
        try {
            if (res != null && sCurrentVirtualDisplay != null) {
                String[] p = res.split("x");
                if (p.length == 2) {
                    int w = Integer.parseInt(p[0].trim());
                    int h = Integer.parseInt(p[1].trim());
                    int dpi = com.tesla.carwith.BridgeServer.getDpi();
                    if (w > 0 && h > 0) {
                        try {
                            Method rm = sCurrentVirtualDisplay.getClass().getMethod("resize", int.class, int.class, int.class);
                            rm.invoke(sCurrentVirtualDisplay, w, h, dpi);
                            log("[Display] VirtualDisplay resized live to " + w + "x" + h);
                        } catch (Throwable t) {
                            log("[Display] Live resize not supported (" + t.getMessage() + "), will rebuild on next connect");
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    public static void saveAudioMode(String mode) {
        if (mode == null) mode = "system";
        sCachedAudioMode = mode;
        sAudioModeCacheTime = SystemClock.elapsedRealtime();
        try {
            File f = new File("/data/local/tmp/tesla_audio_mode");
            try (FileWriter fw = new FileWriter(f, false)) {
                fw.write(mode);
            }
            f.setReadable(true, false);
            f.setWritable(true, false);
        } catch (Throwable ignored) {}
        try {
            File f2 = new File(DATA_DIR + "/audio_mode");
            try (FileWriter fw = new FileWriter(f2, false)) {
                fw.write(mode);
            }
            f2.setReadable(true, false);
            f2.setWritable(true, false);
        } catch (Throwable ignored) {}
        Context ctx = null;
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Method currentAppMethod = atClass.getMethod("currentApplication");
            ctx = (Context) currentAppMethod.invoke(null);
        } catch (Throwable ignored) {}
        if (ctx != null) {
            try {
                android.provider.Settings.Global.putString(ctx.getContentResolver(), "tesla_audio_mode", mode);
            } catch (Throwable ignored) {}
            Intent it = new Intent("com.tesla.carwith.UPDATE_CONFIG");
            it.putExtra("audio_mode", mode);
            it.addFlags(0x01000000 | Intent.FLAG_RECEIVER_FOREGROUND);
            ctx.sendBroadcast(it);
        }

        // 异步触达本地 BridgeServer 开启/停止推流与清空队列
        final String targetM = mode;
        new Thread(() -> {
            try {
                java.net.URL u = new java.net.URL("http://127.0.0.1:8080/api/audio?mode=" + targetM);
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) u.openConnection();
                conn.setConnectTimeout(600);
                conn.setReadTimeout(600);
                conn.getResponseCode();
                conn.disconnect();
            } catch (Throwable ignored) {}
        }).start();

        applyAudioRouting(ctx, mode);
    }

    private static void disconnectPhysicalA2dpDevices(Context ctx, BluetoothAdapter adapter) {
        if (adapter == null) return;
        Context c = (ctx != null) ? ctx : sAppContext;
        if (c == null) c = com.tesla.carwith.BridgeServer.sContext;
        if (c == null) {
            try {
                Class<?> atClass = Class.forName("android.app.ActivityThread");
                Method currentAppMethod = atClass.getMethod("currentApplication");
                c = (Context) currentAppMethod.invoke(null);
            } catch (Throwable ignored) {}
        }
        if (c == null) return;
        try {
            adapter.getProfileProxy(c, new BluetoothProfile.ServiceListener() {
                @Override
                public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    if (profile == BluetoothProfile.A2DP) {
                        try {
                            Method actMethod = proxy.getClass().getMethod("setActiveDevice", BluetoothDevice.class);
                            actMethod.setAccessible(true);
                            actMethod.invoke(proxy, (BluetoothDevice) null);
                            log("[AudioRouting] A2DP proxy.setActiveDevice(null) executed!");
                        } catch (Throwable t) {
                            log("[-] Error calling setActiveDevice(null) on A2DP proxy: " + t.getMessage());
                        }

                        try {
                            Method getConnMethod = proxy.getClass().getMethod("getConnectedDevices");
                            getConnMethod.setAccessible(true);
                            @SuppressWarnings("unchecked")
                            List<BluetoothDevice> devs = (List<BluetoothDevice>) getConnMethod.invoke(proxy);
                            if (devs != null) {
                                for (BluetoothDevice d : devs) {
                                    if (d != null && !VIRTUAL_MAC.equalsIgnoreCase(d.getAddress())) {
                                        try {
                                            Method disMethod = proxy.getClass().getMethod("disconnect", BluetoothDevice.class);
                                            disMethod.setAccessible(true);
                                            disMethod.invoke(proxy, d);
                                            log("[AudioRouting] Disconnected physical A2DP: " + d.getName() + " (" + d.getAddress() + ")");
                                        } catch (Throwable t) {
                                            log("[-] Error disconnecting A2DP device " + d.getAddress() + ": " + t.getMessage());
                                        }
                                    }
                                }
                            }
                        } catch (Throwable t) {
                            log("[-] Error querying connected A2DP devices: " + t.getMessage());
                        }
                        adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy);
                    }
                }
                @Override
                public void onServiceDisconnected(int profile) {}
            }, BluetoothProfile.A2DP);
        } catch (Throwable t) {
            log("[-] Error getting A2DP proxy in disconnectPhysicalA2dpDevices: " + t.getMessage());
        }
    }

    private static void connectPhysicalA2dpDevice(Context ctx, BluetoothAdapter adapter, BluetoothDevice targetDev) {
        if (adapter == null || targetDev == null) return;
        Context c = (ctx != null) ? ctx : sAppContext;
        if (c == null) c = com.tesla.carwith.BridgeServer.sContext;
        if (c == null) {
            try {
                Class<?> atClass = Class.forName("android.app.ActivityThread");
                Method currentAppMethod = atClass.getMethod("currentApplication");
                c = (Context) currentAppMethod.invoke(null);
            } catch (Throwable ignored) {}
        }
        if (c == null) return;
        try {
            adapter.getProfileProxy(c, new BluetoothProfile.ServiceListener() {
                @Override
                public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    if (profile == BluetoothProfile.A2DP) {
                        try {
                            Method connMethod = proxy.getClass().getMethod("connect", BluetoothDevice.class);
                            connMethod.setAccessible(true);
                            connMethod.invoke(proxy, targetDev);
                            log("[AudioRouting] Reconnected physical A2DP: " + targetDev.getName());
                        } catch (Throwable t) {
                            log("[-] Error reconnecting A2DP device: " + t.getMessage());
                        }
                        try {
                            Method actMethod = proxy.getClass().getMethod("setActiveDevice", BluetoothDevice.class);
                            actMethod.setAccessible(true);
                            actMethod.invoke(proxy, targetDev);
                            log("[AudioRouting] A2DP proxy.setActiveDevice(" + targetDev.getName() + ") executed!");
                        } catch (Throwable ignored) {}
                        adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy);
                    }
                }
                @Override
                public void onServiceDisconnected(int profile) {}
            }, BluetoothProfile.A2DP);
        } catch (Throwable t) {
            log("[-] Error getting A2DP proxy in connectPhysicalA2dpDevice: " + t.getMessage());
        }
    }

    public static void applyAudioRouting(Context context, String mode) {
        if (mode == null) mode = "system";
        log("[AudioRouting] Applying audio routing mode: " + mode);
        Context ctx = context;
        if (ctx == null) ctx = sAppContext;
        if (ctx == null) ctx = com.tesla.carwith.BridgeServer.sContext;
        if (ctx == null) {
            try {
                Class<?> atClass = Class.forName("android.app.ActivityThread");
                Method currentAppMethod = atClass.getMethod("currentApplication");
                ctx = (Context) currentAppMethod.invoke(null);
            } catch (Throwable ignored) {}
        }

        final BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        final String fMode = mode;
        final Context finalCtx = ctx;

        new Thread(() -> {
            try {
                Context actCtx = (finalCtx != null) ? finalCtx : sAppContext;
                if (actCtx == null) {
                    try {
                        Class<?> atClass = Class.forName("android.app.ActivityThread");
                        Method currentAppMethod = atClass.getMethod("currentApplication");
                        actCtx = (Context) currentAppMethod.invoke(null);
                    } catch (Throwable ignored) {}
                }
                AudioManager am = null;
                if (actCtx != null) {
                    try { am = (AudioManager) actCtx.getSystemService(Context.AUDIO_SERVICE); } catch (Throwable ignored) {}
                }

                if ("web".equalsIgnoreCase(fMode) || "virtual".equalsIgnoreCase(fMode)) {
                    sVirtualAudioSelected = true;
                    if (am != null) {
                        try { am.setMode(AudioManager.MODE_NORMAL); } catch (Throwable ignored) {}
                        try { am.setSpeakerphoneOn(false); } catch (Throwable ignored) {}
                        try { am.setBluetoothScoOn(false); } catch (Throwable ignored) {}
                        try { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0); } catch (Throwable ignored) {}
                    }
                    try {
                        boolean ok = true;
                        if (actCtx != null) {
                            Intent cap = new Intent("com.tesla.carwith.UPDATE_CONFIG");
                            cap.putExtra("audio_mode", "web");
                            cap.addFlags(0x01000000 | Intent.FLAG_RECEIVER_FOREGROUND);
                            try { actCtx.sendBroadcast(cap); } catch (Throwable ignored) {}
                        }
                        log("[AudioRouting] web capture start ok=" + ok);
                    } catch (Throwable t) {
                        log("[-] Failed to start audio capture: " + t.getMessage());
                    }
                } else {
                    sVirtualAudioSelected = false;
                    try { BridgeServer.stopAudioCapture(); } catch (Throwable ignored) {}
                    try { com.tesla.carwith.CarlinkAudioCapture.stop(); } catch (Throwable ignored) {}
                    if (am != null) {
                        try { am.setMode(AudioManager.MODE_NORMAL); } catch (Throwable ignored) {}
                        try { am.setBluetoothScoOn(false); } catch (Throwable ignored) {}
                        try { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0); } catch (Throwable ignored) {}
                    }

                    if ("bluetooth".equalsIgnoreCase(fMode) || "native".equalsIgnoreCase(fMode)) {
                        BluetoothDevice targetDev = findActiveOrTargetBtDevice(adapter);
                        if (targetDev != null) {
                            try {
                                Method m = BluetoothAdapter.class.getMethod("setActiveDevice", BluetoothDevice.class, int.class);
                                m.setAccessible(true);
                                m.invoke(adapter, targetDev, 2);
                            } catch (Throwable t1) {
                                try {
                                    Method m = BluetoothAdapter.class.getMethod("setActiveDevice", BluetoothDevice.class);
                                    m.setAccessible(true);
                                    m.invoke(adapter, targetDev);
                                } catch (Throwable ignored) {}
                            }
                            if (am != null) {
                                try { am.setBluetoothA2dpOn(true); } catch (Throwable ignored) {}
                                try { am.setSpeakerphoneOn(false); } catch (Throwable ignored) {}
                            }
                        }
                    } else if ("speaker".equalsIgnoreCase(fMode)) {
                        if (am != null) {
                            try { am.setBluetoothA2dpOn(false); } catch (Throwable ignored) {}
                            try { am.setSpeakerphoneOn(true); } catch (Throwable ignored) {}
                        }
                    }
                    if (finalCtx != null) {
                        Intent cap = new Intent("com.tesla.carwith.UPDATE_CONFIG");
                        cap.putExtra("audio_mode", fMode);
                        try { finalCtx.sendBroadcast(cap); } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable t) {
                log("[-] Error in applyAudioRouting: " + t.getMessage());
            }
        }).start();
    }

    private static void sendActiveDeviceChangedBroadcast(Object instance, BluetoothDevice dev) {
        // No-op: Removed fake Bluetooth broadcast recursion to eliminate SystemUI freeze / ANR
    }

    public static String getTargetBtMac() {
        if (sCachedTargetBt != null) return sCachedTargetBt;
        try {
            File fTmp = new File("/data/local/tmp/tesla_target_bt_mac");
            if (fTmp.exists()) {
                try (BufferedReader reader = new BufferedReader(new FileReader(fTmp))) {
                    String line = reader.readLine();
                    if (line != null && !line.trim().isEmpty()) {
                        return line.trim().toLowerCase();
                    }
                }
            }
            File f = new File(DATA_DIR + "/target_bt_mac");
            if (f.exists()) {
                try (BufferedReader reader = new BufferedReader(new FileReader(f))) {
                    String line = reader.readLine();
                    if (line != null && !line.trim().isEmpty()) {
                        return line.trim().toLowerCase();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static void saveDisplayId(int id) {
        try {
            File f = new File("/data/local/tmp/tesla_logical_display_id");
            try (FileWriter writer = new FileWriter(f)) {
                writer.write(String.valueOf(id));
            }
            f.setReadable(true, false);
            f.setWritable(true, false);
        } catch (Throwable ignored) {}
    }

    private static void saveSfDisplayId(String sfId) {
        try {
            File f = new File("/data/local/tmp/tesla_sf_display_id");
            try (FileWriter writer = new FileWriter(f)) {
                writer.write(sfId);
            }
            f.setReadable(true, false);
            f.setWritable(true, false);
        } catch (Throwable ignored) {}
    }

    // =========================================================================
    // 0. 全局 Intent Extra 防丢失兜底 (彻底解决 AOAActivity / PermissionActivity accessory is null)
    // =========================================================================
    private void hookIntentExtras(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            XposedHelpers.findAndHookMethod(
                Intent.class,
                "getParcelableExtra",
                String.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        String key = (String) param.args[0];
                        if ("accessory".equals(key) || "usb_accessory_info".equals(key)) {
                            if (param.getResult() == null) {
                                UsbAccessory mock = createMockUsbAccessory();
                                if (mock != null) {
                                    param.setResult(mock);
                                    log("[Intent Hook] Supplied mock UsbAccessory for key: " + key);
                                }
                            }
                        }
                    }
                }
            );

            // Android 13+ 支持泛型版本
            try {
                XposedHelpers.findAndHookMethod(
                    Intent.class,
                    "getParcelableExtra",
                    String.class,
                    Class.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            String key = (String) param.args[0];
                            if ("accessory".equals(key) || "usb_accessory_info".equals(key)) {
                                if (param.getResult() == null) {
                                    UsbAccessory mock = createMockUsbAccessory();
                                    if (mock != null) {
                                        param.setResult(mock);
                                        log("[Intent Hook v33+] Supplied mock UsbAccessory for key: " + key);
                                    }
                                }
                            }
                        }
                    }
                );
            } catch (Throwable ignored) {}

            // 兜底 AOAActivity 的 startType extra
            try {
                XposedHelpers.findAndHookMethod(
                    Intent.class,
                    "getIntExtra",
                    String.class,
                    int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            String key = (String) param.args[0];
                            if ("startType".equals(key)) {
                                int res = (Integer) param.getResult();
                                if (res <= 0) {
                                    param.setResult(1);
                                }
                            }
                        }
                    }
                );
            } catch (Throwable ignored) {}

            log("[+] Intent extra auto-supply hook installed.");
        } catch (Throwable t) {
            log("[-] Error hooking Intent.getParcelableExtra: " + t.getMessage());
        }
    }

    // =========================================================================
    // 1. 虚拟显示捕获监听
    // =========================================================================
    private void hookVirtualDisplayCapture(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            XposedBridge.hookAllMethods(
                DisplayManager.class,
                "createVirtualDisplay",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        Object result = param.getResult();
                        if (result instanceof VirtualDisplay) {
                            VirtualDisplay vd = (VirtualDisplay) result;
                            sVirtualDisplayActive = true;
                            try { startPixelCopyCapture(); } catch (Throwable ignored) {}
                            if (vd.getDisplay() != null) {
                                int id = vd.getDisplay().getDisplayId();
                                String name = vd.getDisplay().getName();
                                int w = 0, h = 0;
                                try {
                                    w = vd.getDisplay().getWidth();
                                    h = vd.getDisplay().getHeight();
                                } catch (Throwable ignored) {}
                                log("[DisplayManager] VirtualDisplay created! ID=" + id + ", name=" + name + " (" + w + "x" + h + ")");

                                // 严格锁定 1920x1080 的车载主屏幕（CarWith 桌面），一旦绑定绝不被全屏应用创建的子屏幕覆盖（确保左侧 Dock 菜单栏永不丢失）
                                boolean isPrimary = (w == 1920 && h == 1080);
                                boolean currentValid = (sCurrentVirtualDisplay != null && sCurrentVirtualDisplay.getDisplay() != null && sCurrentVirtualDisplay.getDisplay().isValid());
                                if (isPrimary && !currentValid) {
                                    sCurrentVirtualDisplay = vd;
                                    saveDisplayId(id);

                                    // 1. Attach to CarWithDisplayManager (m2.c)
                                    try {
                                        Class<?> m2cClass = XposedHelpers.findClassIfExists("m2.c", lpparam.classLoader);
                                        if (m2cClass != null) {
                                            Object m2Inst = XposedHelpers.callStaticMethod(m2cClass, "e");
                                            if (m2Inst != null) {
                                                XposedHelpers.callMethod(m2Inst, "a", vd);
                                                log("[HookEntry] Attached VirtualDisplay to m2.c (CarWithDisplayManager): ID=" + id);
                                            }
                                        }
                                    } catch (Throwable t) {
                                        log("[-] Error attaching VD to m2.c: " + t.getMessage());
                                    }

                                    // 2. Attach to UIBC channel (u.N)
                                    try {
                                        Object uInst = BridgeServer.getNativeUibcInstance();
                                        if (uInst != null) {
                                            XposedHelpers.callMethod(uInst, "N", vd);
                                            log("[HookEntry] Attached VirtualDisplay to u (UIBC): ID=" + id);
                                        }
                                    } catch (Throwable t) {
                                        log("[-] Error attaching VD to u: " + t.getMessage());
                                    }

                                    // 3. Enable IMS on display ID (a2.x(ctx).i(id, true))
                                    try {
                                        Class<?> a2Class = XposedHelpers.findClassIfExists("com.carwith.common.utils.a2", lpparam.classLoader);
                                        if (a2Class != null) {
                                            Context appCtx = null;
                                            try {
                                                Class<?> atClass = Class.forName("android.app.ActivityThread");
                                                Method currentAppMethod = atClass.getMethod("currentApplication");
                                                appCtx = (Context) currentAppMethod.invoke(null);
                                            } catch (Throwable ignored) {}
                                            if (appCtx != null) {
                                                Object a2Inst = XposedHelpers.callStaticMethod(a2Class, "x", appCtx);
                                                if (a2Inst != null) {
                                                    XposedHelpers.callMethod(a2Inst, "i", id, true);
                                                    log("[HookEntry] Enabled IMS for display ID " + id + " via a2.i");
                                                }
                                            }
                                        }
                                    } catch (Throwable t) {
                                        log("[-] Error enabling IMS in a2: " + t.getMessage());
                                    }

                                    new Thread(() -> {
                                        try {
                                            Thread.sleep(800);
                                            Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", "dumpsys SurfaceFlinger --display-id"});
                                            BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream()));
                                            String line;
                                            while ((line = reader.readLine()) != null) {
                                                if (line.contains("com.miui.carlink") && line.contains("Display")) {
                                                    String[] parts = line.trim().split("\\s+");
                                                    if (parts.length >= 2 && parts[1].matches("\\d+")) {
                                                        saveSfDisplayId(parts[1]);
                                                        log("[DisplayManager] Saved SF Display ID: " + parts[1]);
                                                        break;
                                                    }
                                                }
                                            }
                                        } catch (Throwable ignored) {}
                                    }).start();
                                    try {
                                        com.tesla.carwith.BridgeServer.setVirtualDisplayId(id, name);
                                    } catch (Throwable t) {
                                        log("[-] Failed to notify BridgeServer of VirtualDisplay ID: " + t.getMessage());
                                    }
                                }
                            }
                        }
                    }
                }
            );

            // CarWith 在不同 HyperOS 版本可能通过隐藏接口创建虚拟屏；构造完成后统一接管，
            // 否则 PixelCopy 找不到 Surface，网页会一直显示等待投屏。
            XposedBridge.hookAllConstructors(VirtualDisplay.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    try {
                        if (!(param.thisObject instanceof VirtualDisplay)) return;
                        VirtualDisplay vd = (VirtualDisplay) param.thisObject;
                        Display d = vd.getDisplay();
                        if (d == null) return;
                        int w = d.getWidth(), h = d.getHeight();
                        String name = d.getName() != null ? d.getName() : "";
                        log("[DisplayManager] VirtualDisplay constructor seen: " + d.getDisplayId() + " " + name + " " + w + "x" + h);
                        if (w == 1920 && h == 1080 && (name.contains("carlink") || name.contains("CarWith") || name.contains("com.miui"))) {
                            boolean currentValid = (sCurrentVirtualDisplay != null && sCurrentVirtualDisplay.getDisplay() != null && sCurrentVirtualDisplay.getDisplay().isValid());
                            if (!currentValid) {
                                sVirtualDisplayActive = true;
                                sCurrentVirtualDisplay = vd;
                            saveDisplayId(d.getDisplayId());
                            com.tesla.carwith.BridgeServer.setVirtualDisplayId(d.getDisplayId(), name);
                            startPixelCopyCapture();
                            log("[DisplayManager] Attached primary VirtualDisplay for PixelCopy");
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            });

            // Hook VirtualDisplay.release()
            XposedBridge.hookAllMethods(
                VirtualDisplay.class,
                "release",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        if (param.thisObject == sCurrentVirtualDisplay) {
                            sVirtualDisplayActive = false;
                            sCurrentVirtualDisplay = null;
                            log("[DisplayManager] VirtualDisplay released -> sVirtualDisplayActive = false");
                        }
                    }
                }
            );
            log("[+] DisplayManager.createVirtualDisplay and VirtualDisplay.release hooks installed.");
        } catch (Throwable t) {
            log("[-] Error hooking DisplayManager.createVirtualDisplay: " + t.getMessage());
        }
    }

    // =========================================================================
    // 2. 模拟 USB 虚拟有线通道 (UsbManager AOA Hook)
    // =========================================================================
    private static void discoverExistingCarWithVirtualDisplay(ClassLoader cl) {
        try {
            Class<?> managerCls = XposedHelpers.findClassIfExists("m2.c", cl);
            if (managerCls == null) return;
            Object manager = XposedHelpers.callStaticMethod(managerCls, "e");
            java.util.List<Object> roots = new ArrayList<>();
            if (manager != null) roots.add(manager);
            roots.add(managerCls);
            for (Object root : roots) {
                Class<?> c = (root instanceof Class) ? (Class<?>) root : root.getClass();
                while (c != null && c != Object.class) {
                    for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                        try {
                            f.setAccessible(true);
                            Object value = (root instanceof Class) ? f.get(null) : f.get(root);
                            if (value instanceof VirtualDisplay) {
                                VirtualDisplay vd = (VirtualDisplay) value;
                                Display d = vd.getDisplay();
                                if (d != null && d.getWidth() == 1920 && d.getHeight() == 1080) {
                                    boolean currentValid = (sCurrentVirtualDisplay != null && sCurrentVirtualDisplay.getDisplay() != null && sCurrentVirtualDisplay.getDisplay().isValid());
                                    if (!currentValid) {
                                        sVirtualDisplayActive = true;
                                        sCurrentVirtualDisplay = vd;
                                    saveDisplayId(d.getDisplayId());
                                    com.tesla.carwith.BridgeServer.setVirtualDisplayId(d.getDisplayId(), d.getName());
                                    startPixelCopyCapture();
                                    log("[DisplayManager] Discovered existing CarWith VirtualDisplay " + d.getDisplayId());
                                        return;
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    c = c.getSuperclass();
                }
            }
        } catch (Throwable t) {
            log("[-] Discover existing VD: " + t.getMessage());
        }
    }

    private void hookUsbAoaManager(XC_LoadPackage.LoadPackageParam lpparam) {
        log("[+] Installing UsbManager virtual AOA hooks...");
        try {
            // Hook UsbManager.getAccessoryList()
            XposedHelpers.findAndHookMethod(
                UsbManager.class,
                "getAccessoryList",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        String mode = getConnectionMode();
                        if ("usb".equalsIgnoreCase(mode)) {
                            UsbAccessory acc = createMockUsbAccessory();
                            if (acc != null) {
                                param.setResult(new UsbAccessory[]{ acc });
                            }
                        }
                    }
                }
            );

            // Hook UsbManager.hasPermission(UsbAccessory) -> 永远返回 true (防止 AOAConnectManager 抛出 IllegalArgumentException)
            XposedHelpers.findAndHookMethod(
                UsbManager.class,
                "hasPermission",
                UsbAccessory.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        log("[USB Hook] UsbManager.hasPermission(UsbAccessory) intercepted -> returning true");
                        param.setResult(true);
                    }
                }
            );

            // Hook UsbManager.hasPermission(UsbDevice) -> 备用
            try {
                XposedHelpers.findAndHookMethod(
                    UsbManager.class,
                    "hasPermission",
                    android.hardware.usb.UsbDevice.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            param.setResult(true);
                        }
                    }
                );
            } catch (Throwable ignored) {}

            // Hook UsbManager.requestPermission(UsbAccessory, PendingIntent) -> 立即授权
            try {
                XposedHelpers.findAndHookMethod(
                    UsbManager.class,
                    "requestPermission",
                    UsbAccessory.class,
                    PendingIntent.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            PendingIntent pi = (PendingIntent) param.args[1];
                            if (pi != null) {
                                Intent intent = new Intent();
                                intent.putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, true);
                                intent.putExtra(UsbManager.EXTRA_ACCESSORY, (UsbAccessory) param.args[0]);
                                try {
                                    pi.send();
                                } catch (Throwable ignored) {}
                            }
                            param.setResult(null);
                        }
                    }
                );
            } catch (Throwable ignored) {}

            // Hook UsbManager.openAccessory(UsbAccessory) -> 接入本地 127.0.0.1:20245
            XposedHelpers.findAndHookMethod(
                UsbManager.class,
                "openAccessory",
                UsbAccessory.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        log("[USB AOA] UsbManager.openAccessory called! Connecting to 127.0.0.1:20245...");
                        try {
                            Socket s = new Socket("127.0.0.1", 20245);
                            s.setTcpNoDelay(true);
                            ParcelFileDescriptor pfd = ParcelFileDescriptor.fromSocket(s);
                            param.setResult(pfd);
                            log("[USB AOA] Virtual accessory socket PFD returned successfully!");
                        } catch (Throwable t) {
                            log("[-] Failed to connect virtual AOA socket: " + t.getMessage());
                        }
                    }
                }
            );
            log("[+] UsbManager virtual AOA hooks installed successfully.");
        } catch (Throwable t) {
            log("[-] Error hooking UsbManager: " + t.getMessage());
        }
    }

    public static UsbAccessory createMockUsbAccessory() {
        String vehicle = getVehicleName();
        // ICCOA 合规配件序列号（必须以分号分割且至少包含6段：设备名;VIDPID;厂商;协议版本;carVersionCode;额外）
        String iccoaSerial = vehicle + ";00010001;Tesla;1;1.3;1";
        try {
            Constructor<?> ctor = UsbAccessory.class.getDeclaredConstructor(
                String.class, String.class, String.class, String.class, String.class, String.class
            );
            ctor.setAccessible(true);
            return (UsbAccessory) ctor.newInstance(
                "Tesla", "CarLink", "Tesla CarWith", "5.3.11.2", "http://t.carwith.com", iccoaSerial
            );
        } catch (Throwable t) {
            try {
                return (UsbAccessory) XposedHelpers.newInstance(
                    UsbAccessory.class,
                    "Tesla", "CarLink", "Tesla CarWith", "5.3.11.2", "http://t.carwith.com", iccoaSerial
                );
            } catch (Throwable t2) {
                log("[-] Error creating UsbAccessory: " + t2.getMessage());
                return null;
            }
        }
    }

    // =========================================================================
    // 3. MultiDex 生命周期与次级 DEX 类挂钩
    // =========================================================================
    private void hookMultiDexLifecycle(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            // 1. Hook Application.onCreate (此时 MultiDex 必已安装完毕)
            XposedHelpers.findAndHookMethod(
                Application.class,
                "onCreate",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        Application app = (Application) param.thisObject;
                        if (app != null && "com.miui.carlink".equals(app.getPackageName())) {
                            log("[+] Application.onCreate called for com.miui.carlink! Loading cast framework hooks...");
                            hookAllCastClasses(app.getClassLoader());
                        }
                    }
                }
            );

            // 2. 备用 Hook ContextWrapper.attachBaseContext
            XposedHelpers.findAndHookMethod(
                ContextWrapper.class,
                "attachBaseContext",
                Context.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        Context ctx = (Context) param.args[0];
                        if (ctx != null && "com.miui.carlink".equals(ctx.getPackageName())) {
                            hookAllCastClasses(ctx.getClassLoader());
                        }
                    }
                }
            );
            log("[+] MultiDex hooks installed successfully.");
        } catch (Throwable t) {
            log("[-] Error hooking MultiDex: " + t.getMessage());
        }
    }

    private synchronized void hookAllCastClasses(ClassLoader classLoader) {
        if (sMultiDexHooked || classLoader == null) return;
        sMultiDexHooked = true;
        log("[+] MultiDex loaded, installing deep CarLink framework hooks...");

        // 1. ClientKeyNegotiator 鉴权全通过
        hookKeyNegotiatorAuth(classLoader);

        // 2. AOAPreambleParser (q9.e.i) 串号强校验通过
        hookIccoaAccessoryValidation(classLoader);

        // 3. CarlinkService.u 配件解析兜底
        hookCarlinkServiceDeviceInfo(classLoader);

        // 4. CloudControlMgr (m9.a) 云控认证直接放行
        hookCloudControlMgr(classLoader);

        // 5. CastingActivity 后台不断开保护
        hookCastingActivityKeepAlive(classLoader);

        // 6. AOAConnectManager (q9.d) 消除 RTP(15550) 与 AUTH(57209) 阻塞，极速建立有线车联
        hookAoaConnectManager(classLoader);

        // 7. CarlinkService 自动免密直连 (跳过二次确认弹窗直接发起有线/无线 AOA 连接)
        hookCarlinkServiceAutoConnect(classLoader);

        // 8. CastingActivity 零点击直连 (阻断 j1 确认弹窗展示，直接执行 k1 连接)
        hookCastingActivityAutoConfirm(classLoader);

        // 9. CastController & CarlinkStateMachine 投屏错误阻断与虚拟显示直连跃迁
        hookCastControllerAndStateMachine(classLoader);

        // 10. Hook com.miui.carlink.databus.u 原生触控与按键注入通道
        hookUibcChannel(classLoader);

        // 11. Hook 车机端 CarWith 设置界面，动态注入“音频输出”选项
        hookInCarSettings(classLoader);

            // 截屏等投屏通知：在动作条上追加「断开」按钮
            try {
                Class<?> nbCls = android.app.Notification.Builder.class;
                XposedBridge.hookAllMethods(nbCls, "addAction", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        try {
                            if (param.args == null || param.args.length == 0) return;
                            Object act = param.args[0];
                            if (!(act instanceof android.app.Notification.Action)) return;
                            android.app.Notification.Action a = (android.app.Notification.Action) act;
                            CharSequence t = a.title;
                            if (t == null) return;
                            String ts = t.toString();
                            if (!(ts.contains("截") || ts.toLowerCase().contains("screen"))) return;
                            Context nctx = null;
                            try {
                                Class<?> atClass = Class.forName("android.app.ActivityThread");
                                Method currentAppMethod = atClass.getMethod("currentApplication");
                                nctx = (Context) currentAppMethod.invoke(null);
                            } catch (Throwable ignored) {}
                            if (nctx == null) return;
                            Intent dis = new Intent("com.tesla.carwith.ACTION_DISCONNECT");
                            dis.setComponent(new android.content.ComponentName("com.tesla.carwith.virtualizer", "com.tesla.carwith.virtualizer.DisconnectReceiver"));
                            PendingIntent disPi = PendingIntent.getBroadcast(
                                    nctx, 301, dis,
                                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                            // Builder.addAction 不便回插，改走 notify 后处理；这里只打日志
                            log("[Notif] screenshot action seen: " + ts + " (will append disconnect on notify)");
                        } catch (Throwable ignored) {}
                    }
                });
            } catch (Throwable ignored) {}

            try {
                Class<?> nmCls = android.app.NotificationManager.class;
                XposedBridge.hookAllMethods(nmCls, "notify", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        try {
                            Object notifObj = null;
                            for (Object a : param.args) {
                                if (a instanceof android.app.Notification) { notifObj = a; break; }
                            }
                            if (notifObj == null) return;
                            android.app.Notification n = (android.app.Notification) notifObj;
                            // MIUI 焦点通知：重写 actions，截图在左、断开在右（原截图位）
                            try {
                                Bundle ex = n.extras;
                                if (ex != null) {
                                    String fp = ex.getString("miui.focus.param");
                                    if (fp != null && fp.contains("CAPTURE_SCREEN")) {
                                        String disc = "intent:#Intent;action=com.tesla.carwith.ACTION_DISCONNECT;component=com.tesla.carwith.virtualizer/com.tesla.carwith.virtualizer.DisconnectReceiver;end";
                                        // 在 actions 数组：保留截图在前，追加断开在后（右）
                                        String one = "{\n      \"actionIcon\": \"miui.focus.pic_action_1_1\",\n      \"actionIconDark\": \"miui.focus.pic_action_1\",\n      \"actionIntentType\": \"2\",\n      \"actionIntent\": \"intent:#Intent;action=com.miui.carlink.action.CAPTURE_SCREEN_ACTION;package=com.miui.carlink;end\"\n    }";
                                        String two = "{\n      \"actionIcon\": \"miui.focus.pic_action_2_1\",\n      \"actionIconDark\": \"miui.focus.pic_action_2\",\n      \"actionIntentType\": \"2\",\n      \"actionIntent\": \"" + disc + "\"\n    }";
                                        int ai = fp.indexOf("\"actions\":");
                                        if (ai >= 0) {
                                            int br = fp.indexOf('[', ai);
                                            int be = fp.indexOf(']', br);
                                            if (br > 0 && be > br) {
                                                String replaced = fp.substring(0, br) + "[\n      " + one + ",\n      " + two + "\n    ]" + fp.substring(be + 1);
                                                ex.putString("miui.focus.param", replaced);
                                                log("[Notif] focus actions -> [截图][断开]");
                                            }
                                        }
                                    }
                                }
                            } catch (Throwable t3) {
                                log("[-] focus param rewrite: " + t3.getMessage());
                            }
                            boolean hasShot = false;
                            CharSequence ttl = null;
                            try { ttl = n.extras.getCharSequence("android.title"); } catch (Throwable ignored) {}
                            CharSequence txt = null;
                            try { txt = n.extras.getCharSequence("android.text"); } catch (Throwable ignored) {}
                            if (n.actions != null) {
                                for (android.app.Notification.Action act : n.actions) {
                                    CharSequence t = act != null ? act.title : null;
                                    if (t != null) {
                                        String ts = t.toString();
                                        if (ts.contains("截") || ts.toLowerCase().contains("screen") || ts.contains("截图")
                                                || ts.contains("投屏") || ts.contains("车机")) {
                                            hasShot = true;
                                            break;
                                        }
                                    }
                                }
                            }
                            String all = (ttl != null ? ttl.toString() : "") + " " + (txt != null ? txt.toString() : "");
                            if (!hasShot && (all.contains("截") || all.contains("投屏") || all.toLowerCase().contains("cast"))) {
                                hasShot = true;
                            }
                            if (!hasShot) return;
                            // 已有断开按钮则跳过
                            if (n.actions != null) {
                                for (android.app.Notification.Action act : n.actions) {
                                    CharSequence t = act != null ? act.title : null;
                                    if (t != null && t.toString().contains("断开")) return;
                                }
                            }
                            Context nctx = null;
                            try {
                                Class<?> atClass = Class.forName("android.app.ActivityThread");
                                Method currentAppMethod = atClass.getMethod("currentApplication");
                                nctx = (Context) currentAppMethod.invoke(null);
                            } catch (Throwable ignored) {}
                            if (nctx == null) return;
                            Intent dis = new Intent("com.tesla.carwith.ACTION_DISCONNECT");
                            dis.setComponent(new android.content.ComponentName("com.tesla.carwith.virtualizer", "com.tesla.carwith.virtualizer.DisconnectReceiver"));
                            PendingIntent disPi = PendingIntent.getBroadcast(
                                    nctx, 300, dis,
                                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                            android.app.Notification.Action disAct = new android.app.Notification.Action.Builder(
                                    android.R.drawable.ic_menu_close_clear_cancel, "断开", disPi).build();
                            int oldLen = n.actions != null ? n.actions.length : 0;
                            try {
                                android.app.Notification.Action[] merged = new android.app.Notification.Action[oldLen + 1];
                                if (oldLen > 0) System.arraycopy(n.actions, 0, merged, 0, oldLen);
                                merged[oldLen] = disAct;
                                n.actions = merged;
                                log("[Notif] Added disconnect action to screenshot/cast notification");
                            } catch (Throwable t2) {
                                log("[-] notif actions merge skip: " + t2.getMessage());
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                log("[+] NotificationManager.notify hook for screenshot disconnect action");
            } catch (Throwable t) {
                log("[-] notify hook failed: " + t.getMessage());
            }

        // 12. Hook synergy_mode 与 a2 输入事件注入，彻底解决三方应用触控失效
        hookSynergyModeAndInputInjection(classLoader);
    }

    private void hookSynergyModeAndInputInjection(ClassLoader classLoader) {
        try {
            XposedHelpers.findAndHookMethod(
                android.provider.Settings.Secure.class,
                "getInt",
                android.content.ContentResolver.class,
                String.class,
                int.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        if ("synergy_mode".equals(param.args[1])) {
                            param.setResult(1);
                        }
                    }
                }
            );
            log("[+] Hooked Settings.Secure.getInt(synergy_mode) -> 1");
        } catch (Throwable t) {
            log("[-] Error hooking synergy_mode: " + t.getMessage());
        }

        try {
            Class<?> a2Cls = XposedHelpers.findClassIfExists("com.carwith.common.utils.a2", classLoader);
            if (a2Cls != null) {
                XposedBridge.hookAllMethods(a2Cls, "M", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        if (param.args != null && param.args.length >= 3) {
                            if (param.args[2] == null || ((Number) param.args[2]).intValue() <= 0) {
                                int disp = BridgeServer.getActiveDisplayIdInt();
                                if (disp > 0) {
                                    param.args[2] = disp;
                                }
                            }
                        }
                    }
                });

                XposedBridge.hookAllMethods(a2Cls, "N", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        if (param.args != null && param.args.length >= 3) {
                            if (param.args[2] == null || ((Number) param.args[2]).intValue() <= 0) {
                                int disp = BridgeServer.getActiveDisplayIdInt();
                                if (disp > 0) {
                                    param.args[2] = disp;
                                }
                            }
                        }
                    }
                });
                // 把 a2 单例注册给 BridgeServer，否则触控注入会 a2 not ready
                XposedBridge.hookAllConstructors(a2Cls, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        try {
                            BridgeServer.registerNativeA2(param.thisObject);
                            log("[Touch] a2 instance registered from constructor");
                        } catch (Throwable ignored) {}
                    }
                });
                try {
                    for (Method m : a2Cls.getDeclaredMethods()) {
                        if ("x".equals(m.getName()) && m.getParameterTypes().length == 1) {
                            XposedBridge.hookMethod(m, new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                    try {
                                        Object r = param.getResult();
                                        if (r != null) {
                                            BridgeServer.registerNativeA2(r);
                                            log("[Touch] a2 instance registered from x()");
                                        }
                                    } catch (Throwable ignored) {}
                                }
                            });
                            break;
                        }
                    }
                } catch (Throwable ignored) {}
log("[+] Hooked com.carwith.common.utils.a2 M and N for displayId fallback.");
            }
        } catch (Throwable t) {
            log("[-] Error hooking a2 M/N: " + t.getMessage());
        }
    }

    // 1. ClientKeyNegotiator & s9.e 鉴权与密钥协商免密直通
    @SuppressWarnings("unchecked")
    private void hookKeyNegotiatorAuth(ClassLoader classLoader) {
        try {
            // A. Hook s9.e / n9.e 核心 PIN 计算函数 i(byte[], byte[])，彻底防止 "pin is empty or too short when requested"
            String[] keyTargets = new String[]{"s9.e", "n9.e"};
            for (String targetCls : keyTargets) {
                try {
                    Class<?> sCls = XposedHelpers.findClassIfExists(targetCls, classLoader);
                    if (sCls != null) {
                        for (Method m : sCls.getDeclaredMethods()) {
                            if ("i".equals(m.getName()) && m.getParameterCount() == 2 &&
                                m.getParameterTypes()[0] == byte[].class && m.getParameterTypes()[1] == byte[].class) {
                                XposedBridge.hookMethod(m, new XC_MethodHook() {
                                    @Override
                                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                        byte[] pin = (byte[]) param.args[1];
                                        if (pin == null || pin.length < 4) {
                                            param.args[1] = "000000".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                                            log("[KeyNegotiator] " + targetCls + ".i empty pin intercepted -> supplied default '000000'");
                                        }
                                    }
                                });
                                log("[+] Hooked " + targetCls + ".i to prevent empty PIN exception.");
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }

            // B. Hook ClientKeyNegotiator
            Class<?> negotiatorClass = XposedHelpers.findClassIfExists(
                "com.miui.carlink.castfwk.negotiator.ClientKeyNegotiator", classLoader
            );
            if (negotiatorClass != null) {
                Class<? extends Enum> resultEnum = (Class<? extends Enum>) XposedHelpers.findClassIfExists(
                    "com.miui.carlink.castfwk.negotiator.ClientKeyNegotiator$Result", classLoader
                );
                Object okResult = null;
                if (resultEnum != null) {
                    try {
                        okResult = Enum.valueOf(resultEnum, "OK");
                    } catch (Throwable ignored) {}
                }
                final Object finalOkResult = okResult;

                for (Method m : negotiatorClass.getDeclaredMethods()) {
                    if (m.getReturnType() == resultEnum) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                log("[AuthNegotiator] ClientKeyNegotiator." + m.getName() + " bypassed -> Result.OK");
                                if (finalOkResult != null) {
                                    param.setResult(finalOkResult);
                                }
                            }
                        });
                        log("[+] Hooked ClientKeyNegotiator." + m.getName() + " -> Result.OK");
                    } else if ("C".equals(m.getName()) && m.getReturnType() == boolean.class) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                log("[AuthNegotiator] ClientKeyNegotiator.C bypassed -> true");
                                param.setResult(true);
                            }
                        });
                        log("[+] Hooked ClientKeyNegotiator.C -> true");
                    } else if ("z".equals(m.getName()) && m.getParameterCount() >= 3 && m.getParameterTypes()[2] == String.class) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                String pin = (String) param.args[2];
                                if (pin == null || pin.isEmpty()) {
                                    param.args[2] = "000000";
                                    log("[AuthNegotiator] ClientKeyNegotiator.z empty pin string intercepted -> supplied '000000'");
                                }
                            }
                        });
                        log("[+] Hooked ClientKeyNegotiator.z (PIN String)");
                    } else if ("A".equals(m.getName()) && m.getParameterCount() >= 3 && m.getParameterTypes()[2] == byte[].class) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                byte[] pin = (byte[]) param.args[2];
                                if (pin == null || pin.length < 4) {
                                    param.args[2] = "000000".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                                    log("[AuthNegotiator] ClientKeyNegotiator.A empty pin bytes intercepted -> supplied '000000'");
                                }
                            }
                        });
                        log("[+] Hooked ClientKeyNegotiator.A (PIN byte[])");
                    }
                }
            }
        } catch (Throwable t) {
            log("[-] Error hooking ClientKeyNegotiator: " + t.getMessage());
        }
    }

    // 2. AOAPreambleParser (v9.e / q9.e)
    private void hookIccoaAccessoryValidation(ClassLoader classLoader) {
        String[] targets = new String[]{"v9.e", "q9.e"};
        for (String targetCls : targets) {
            try {
                Class<?> cls = XposedHelpers.findClassIfExists(targetCls, classLoader);
                if (cls != null) {
                    for (Method m : cls.getDeclaredMethods()) {
                        if ("i".equals(m.getName()) && m.getParameterCount() == 1 && m.getParameterTypes()[0] == String.class) {
                            XposedBridge.hookMethod(m, new XC_MethodHook() {
                                @Override
                                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                    String serial = (String) param.args[0];
                                    if (serial == null || !serial.contains(";")) {
                                        param.args[0] = getVehicleName() + ";00010001;Tesla;1;1.3;1";
                                    }
                                }

                                @Override
                                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                    param.setResult(true);
                                    try {
                                        XposedHelpers.setStaticObjectField(cls, "a", new String[]{
                                            getVehicleName(), "00010001", "Tesla", "1", "1.3", "1"
                                        });
                                    } catch (Throwable ignored) {}
                                }
                            });
                            log("[+] Hooked " + targetCls + ".i: forced ICCOA serial validation success.");
                            break;
                        }
                    }
                }
            } catch (Throwable t) {
                log("[-] Error hooking " + targetCls + ": " + t.getMessage());
            }
        }
    }

    // 3. CarlinkService.u
    private void hookCarlinkServiceDeviceInfo(ClassLoader classLoader) {
        try {
            Class<?> serviceClass = XposedHelpers.findClassIfExists(
                "com.miui.carlink.castfwk.CarlinkService", classLoader
            );
            if (serviceClass != null) {
                for (Method m : serviceClass.getDeclaredMethods()) {
                    if ("u".equals(m.getName()) && m.getParameterCount() == 1 && m.getParameterTypes()[0] == UsbAccessory.class) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                if (param.getResult() == null) {
                                    log("[CarlinkService] u() returned null, constructing mock UsbDeviceInfo...");
                                    try {
                                        Class<?> devInfoClass = XposedHelpers.findClass(
                                            "com.miui.carlink.castfwk.domain.UsbDeviceInfo", classLoader
                                        );
                                        Object dev = devInfoClass.newInstance();
                                        XposedHelpers.setObjectField(dev, "a", getVehicleName());
                                        XposedHelpers.setObjectField(dev, "b", "0001");
                                        XposedHelpers.setObjectField(dev, "c", "Tesla");
                                        XposedHelpers.setObjectField(dev, "d", "0001");
                                        XposedHelpers.setObjectField(dev, "e", "1");
                                        XposedHelpers.setObjectField(dev, "f", "1.3");
                                        XposedHelpers.setObjectField(dev, "g", "1");
                                        param.setResult(dev);
                                        log("[CarlinkService] Mock UsbDeviceInfo successfully populated!");
                                    } catch (Throwable t) {
                                        log("[-] Failed to create mock UsbDeviceInfo: " + t.getMessage());
                                    }
                                }
                            }
                        });
                        log("[+] Hooked CarlinkService.u for UsbDeviceInfo creation.");
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            log("[-] Error hooking CarlinkService.u: " + t.getMessage());
        }
    }

    // 4. CloudControlMgr (r9.a / m9.a)
    private void hookCloudControlMgr(ClassLoader classLoader) {
        String[] targets = new String[]{"r9.a", "m9.a"};
        for (String targetCls : targets) {
            try {
                Class<?> cloudClass = XposedHelpers.findClassIfExists(targetCls, classLoader);
                if (cloudClass != null) {
                    for (Method m : cloudClass.getDeclaredMethods()) {
                        if ("r".equals(m.getName()) && m.getParameterCount() == 0 && m.getReturnType() == boolean.class) {
                            // r() 为 isForceUpgrade 强更检查，必须返回 false，否则 CastingActivity.onCreate 会提前退出
                            XposedBridge.hookMethod(m, new XC_MethodHook() {
                                @Override
                                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                    param.setResult(false);
                                }
                            });
                        } else if ("s".equals(m.getName()) && m.getParameterCount() == 0 && m.getReturnType() == boolean.class) {
                            // s() 为 isSwitchCloud 云控开关，返回 true
                            XposedBridge.hookMethod(m, new XC_MethodHook() {
                                @Override
                                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                    param.setResult(true);
                                }
                            });
                        } else if ("l".equals(m.getName()) && m.getParameterCount() == 2) {
                            // waitAuthResult -> 直接回调 a(true)
                            XposedBridge.hookMethod(m, new XC_MethodHook() {
                                @Override
                                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                    Object cb = param.args[0];
                                    if (cb != null && !isBtConnectPromptEnabled()) {
                                        log("[" + targetCls + "] waitAuthResult auto callback.a(true) (silent mode)");
                                        try {
                                            XposedHelpers.callMethod(cb, "a", true);
                                            param.setResult(null);
                                        } catch (Throwable t) {
                                            log("[-] Callback invocation failed: " + t.getMessage());
                                        }
                                    } else {
                                        log("[" + targetCls + "] waitAuthResult kept -> native connect dialog will show");
                                    }
                                }
                            });
                        }
                    }
                    log("[+] Hooked CloudControlMgr (" + targetCls + ") authentication checks.");
                }
            } catch (Throwable t) {
                log("[-] Error hooking " + targetCls + ": " + t.getMessage());
            }
        }
    }

    // 5. CastingActivity 后台不断开保护
    private void hookCastingActivityKeepAlive(ClassLoader classLoader) {
        try {
            Class<?> castingClass = XposedHelpers.findClassIfExists(
                "com.miui.carlink.castfwk.CastingActivity", classLoader
            );
            if (castingClass != null) {
                // Hook onCreate: 记录当前活跃的 CastingActivity 引用
                for (Method m : castingClass.getDeclaredMethods()) {
                    if ("onCreate".equals(m.getName()) && m.getParameterCount() == 1) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                sCastingActivityRef = new java.lang.ref.WeakReference<>((Activity) param.thisObject);
                                sExplicitDisconnecting = false;
                                log("[CastingActivity] onCreate: captured CastingActivity reference.");
                            }
                        });
                    }
                }

                // Hook onStop(): 切换后台或被弹窗遮挡时，重置断开判定标志 R 与 S 为 false
                Method onStopMethod = null;
                try {
                    onStopMethod = castingClass.getDeclaredMethod("onStop");
                } catch (NoSuchMethodException e) {
                    try {
                        onStopMethod = castingClass.getMethod("onStop");
                    } catch (Throwable ignored) {}
                }
                if (onStopMethod != null) {
                    XposedBridge.hookMethod(onStopMethod, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            if (!sExplicitDisconnecting) {
                                log("[CastingActivity] onStop() invoked, resetting disconnect flags (R/S = false)...");
                                try {
                                    XposedHelpers.setBooleanField(param.thisObject, "R", false);
                                } catch (Throwable ignored) {}
                                try {
                                    XposedHelpers.setBooleanField(param.thisObject, "S", false);
                                } catch (Throwable ignored) {}
                            } else {
                                log("[CastingActivity] Explicit disconnect in progress, allowing onStop.");
                            }
                        }
                    });
                    log("[+] Hooked CastingActivity.onStop to prevent background disconnect.");
                }

                Method onDestroyMethod = null;
                try {
                    onDestroyMethod = castingClass.getDeclaredMethod("onDestroy");
                } catch (Throwable ignored) {
                    try {
                        onDestroyMethod = castingClass.getMethod("onDestroy");
                    } catch (Throwable ignored2) {}
                }
                if (onDestroyMethod != null) {
                    XposedBridge.hookMethod(onDestroyMethod, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            if (!sExplicitDisconnecting) {
                                log("[CastingActivity] onDestroy() invoked, resetting disconnect flags (R/S = false)...");
                                try {
                                    XposedHelpers.setBooleanField(param.thisObject, "R", false);
                                } catch (Throwable ignored) {}
                                try {
                                    XposedHelpers.setBooleanField(param.thisObject, "S", false);
                                } catch (Throwable ignored) {}
                            } else {
                                log("[CastingActivity] Explicit disconnect in progress, allowing onDestroy.");
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            if (sCastingActivityRef != null && sCastingActivityRef.get() == param.thisObject) {
                                sCastingActivityRef = null;
                            }
                            // CastingActivity 只是过渡页，销毁属正常交接，不能重置投屏触发标志
                            log("[CastingActivity] onDestroy complete: cleared sCastingActivityRef (trigger flag kept).");
                        }
                    });
                    log("[+] Hooked CastingActivity.onDestroy to manage active casting lifecycle.");
                }

                // a2 (CarWith 4.x) 与 U1 (CarWith 3.x) 均为断开执行函数，非主动断开时予以拦截
                for (Method m : castingClass.getDeclaredMethods()) {
                    if (("a2".equals(m.getName()) || "U1".equals(m.getName())) && m.getParameterCount() == 0) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                if (!sExplicitDisconnecting) {
                                    log("[CastingActivity] Disconnect (" + m.getName() + ") intercepted and suppressed to maintain virtual car machine stream!");
                                    param.setResult(null);
                                } else {
                                    log("[CastingActivity] Explicit disconnect (" + m.getName() + ") permitted!");
                                }
                            }
                        });
                        log("[+] Hooked CastingActivity." + m.getName() + " to guard connection active.");
                    }
                }
            }
        } catch (Throwable t) {
            log("[-] Error hooking CastingActivity: " + t.getMessage());
        }
    }

    // 6. AOAConnectManager (v9.d / q9.d) 解决 RTP(15550) 和 AUTH(57209) 空等待问题，极速建立有线车联
    private void hookAoaConnectManager(ClassLoader classLoader) {
        String[] targets = new String[]{"v9.d", "q9.d"};
        for (String targetCls : targets) {
            try {
                Class<?> dClass = XposedHelpers.findClassIfExists(targetCls, classLoader);
                if (dClass != null) {
                    for (java.lang.reflect.Method m : dClass.getDeclaredMethods()) {
                        if ("p".equals(m.getName())) {
                            m.setAccessible(true);
                            XposedBridge.hookMethod(m, new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                    android.util.SparseArray<?> arr = (android.util.SparseArray<?>) XposedHelpers.getObjectField(param.thisObject, "a");
                                    if (arr != null) {
                                        arr.remove(15550);
                                        arr.remove(57209);
                                        log("[AOA] Hooked " + targetCls + ".p: pruned RTP(15550) and AUTH(57209) from required sockets map");
                                    }
                                }
                            });
                            log("[+] Successfully hooked " + targetCls + ".p via reflection.");
                        } else if ("c".equals(m.getName())) {
                            m.setAccessible(true);
                            XposedBridge.hookMethod(m, new XC_MethodHook() {
                                @Override
                                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                    android.util.SparseArray<?> arr = (android.util.SparseArray<?>) XposedHelpers.getObjectField(param.thisObject, "a");
                                    if (arr != null) {
                                        arr.remove(15550);
                                        arr.remove(57209);
                                    }
                                }

                                @Override
                                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                    try {
                                        boolean ready = (boolean) XposedHelpers.getBooleanField(param.thisObject, "b");
                                        if (!ready) {
                                            android.util.SparseArray<?> arr = (android.util.SparseArray<?>) XposedHelpers.getObjectField(param.thisObject, "a");
                                            if (arr != null && (arr.size() == 0 || (arr.indexOfKey(7236) >= 0 && arr.get(7236) != null))) {
                                                XposedHelpers.setBooleanField(param.thisObject, "b", true);
                                                log("[AOA] Hooked " + targetCls + ".c: RTSP(7236) ready -> forced b=true");
                                                try {
                                                    XposedHelpers.callMethod(param.thisObject, "j");
                                                    log("[AOA] Called " + targetCls + ".j() -> aoa NetworkReady triggered!");
                                                } catch (Throwable t1) {
                                                    Object cb = XposedHelpers.getObjectField(param.thisObject, "f");
                                                    if (cb != null) {
                                                        try {
                                                            XposedHelpers.callMethod(cb, "a");
                                                            log("[AOA] Notified listener " + targetCls + "$a.a() -> aoa NetworkReady triggered!");
                                                        } catch (Throwable ignored) {}
                                                    }
                                                }
                                            }
                                        }
                                    } catch (Throwable t2) {
                                        log("[-] Error in " + targetCls + ".c after hook: " + t2.getMessage());
                                    }
                                }
                            });
                            log("[+] Successfully hooked " + targetCls + ".c via reflection.");
                        }
                    }
                }
            } catch (Throwable t) {
                log("[-] Error hooking " + targetCls + ": " + t.getMessage());
            }
        }
    }

    // 7. CarlinkService 自动免密直连 (跳过二次确认弹窗直接发起有线/无线 AOA 连接)
    private void hookCarlinkServiceAutoConnect(ClassLoader classLoader) {
        try {
            Class<?> serviceClass = XposedHelpers.findClassIfExists(
                "com.miui.carlink.castfwk.CarlinkService", classLoader
            );
            if (serviceClass != null) {
                // Hook CarlinkService.l(String, boolean) -> 返回 true，直接进入有线车联 k:()V，无需弹窗确认
                for (Method m : serviceClass.getDeclaredMethods()) {
                    if ("l".equals(m.getName()) && m.getParameterCount() == 2 &&
                        m.getParameterTypes()[0] == String.class && m.getParameterTypes()[1] == boolean.class) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                if (isBtConnectPromptEnabled()) {
                                    // 保留原生二次确认弹窗
                                    log("[AutoConnect] CarlinkService.l kept native confirm (prompt enabled).");
                                } else {
                                    log("[AutoConnect] CarlinkService.l(" + param.args[0] + ", " + param.args[1] + ") intercepted -> returning true for instant auto-connect!");
                                    param.setResult(true);
                                }
                            }
                        });
                        log("[+] Hooked CarlinkService.l: auto-connect forced to true.");
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            log("[-] Error hooking CarlinkService.l: " + t.getMessage());
        }
    }

    // 8. CastingActivity 零点击直连 (阻断弹窗展示，直接执行连接)
    private void hookCastingActivityAutoConfirm(ClassLoader classLoader) {
        try {
            // 1. Hook c2.f.o() -> return true (标记所有设备为免确认自连接)
            Class<?> c2fClass = XposedHelpers.findClassIfExists("c2.f", classLoader);
            if (c2fClass != null) {
                for (Method m : c2fClass.getDeclaredMethods()) {
                    if ("o".equals(m.getName()) && m.getParameterCount() == 0 && m.getReturnType() == boolean.class) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                try {
                                    if (!isBtConnectPromptEnabled()) {
                                        param.setResult(true);
                                    }
                                    // 弹窗模式下不改返回值，交给 CarWith 自身逻辑，避免版本差异导致闪退
                                } catch (Throwable ignored) {}
                            }
                        });
                        log("[+] Hooked c2.f.o: confirm policy follows bt_prompt setting");
                        break;
                    }
                }
            }

            // 2. Hook CastingActivity.n1() / j1() -> 拦截投屏确认弹窗，实现零点击静默直连
            Class<?> castingClass = XposedHelpers.findClassIfExists(
                "com.miui.carlink.castfwk.CastingActivity", classLoader
            );
            if (castingClass != null) {
                for (Method m : castingClass.getDeclaredMethods()) {
                    if ("n1".equals(m.getName()) && m.getParameterCount() == 0) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                // n1 会 finish 掉 CastingActivity（导致一直停在等待投屏页），必须始终拦截
                                log("[AutoConnect] CastingActivity.n1() suppressed (prevents activity finish).");
                                param.setResult(null);
                            }
                        });
                        log("[+] Hooked CastingActivity.n1: always suppressed.");
                    } else if ("j1".equals(m.getName()) && m.getParameterCount() == 0) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                if (!isBtConnectPromptEnabled()) {
                                    log("[AutoConnect] CastingActivity.j1() suppressed (silent auto-connect).");
                                    param.setResult(null);
                                } else {
                                    log("[AutoConnect] CastingActivity.j1() kept -> native confirm dialog will show.");
                                }
                            }
                        });
                        log("[+] Hooked CastingActivity.j1: dialog shown when prompt enabled.");
                    }
                }
            }
        } catch (Throwable t) {
            log("[-] Error hooking CastingActivity auto-confirm: " + t.getMessage());
        }
    }

    // =========================================================================
    // 9. CastController & CarlinkStateMachine 投屏错误阻断与虚拟显示直连跃迁
    // =========================================================================
    private static volatile ImageReader sVirtualImageReader = null;
    private static volatile Thread sPixelCopyThread = null;
    private static volatile boolean sPixelCopyRunning = false;
    private static final long FRAME_INTERVAL_NS = 16666667L;
    private static long nextFrameNs = 0;
    private static volatile long sLastPcLog = 0;

    /** 从真实 VirtualDisplay 用 PixelCopy 抓帧（ImageReader 表面经常收不到 CarWith 渲染） */
    /** 断开投屏时停止抓帧，恢复等待页 */
    public static void stopPixelCopyCapture() {
        sPixelCopyRunning = false;
        try {
            if (sVirtualImageReader != null) {
                sVirtualImageReader.close();
                sVirtualImageReader = null;
            }
        } catch (Throwable ignored) {}
        sVirtualDisplayTriggered = false;
        sVirtualDisplayActive = false;
        log("[PixelCopy] stop requested");
    }

    public static void startPixelCopyCapture() {
        if (sPixelCopyRunning && sPixelCopyThread != null && sPixelCopyThread.isAlive()) return;
        sPixelCopyRunning = false;
        sPixelCopyRunning = true;
        sPixelCopyThread = new Thread(() -> {
            log("[PixelCopy] Capture thread started");
            Bitmap bmp = null;
            int lastW = 0, lastH = 0;
            android.os.HandlerThread ht = new android.os.HandlerThread("PixelCopyCB");
            ht.start();
            Handler cbHandler = new Handler(ht.getLooper());
            final Object lock = new Object();
            final boolean[] done = new boolean[1];
            while (sPixelCopyRunning && sRunningCompat()) {
                try {
                    boolean clients = com.tesla.carwith.BridgeServer.hasActiveStreamClients();
                    if (!clients) {
                        Thread.sleep(200);
                        continue;
                    }
                    if ((System.currentTimeMillis() / 2000) % 2 == 0) {
                        // throttled breadcrumb
                    }
                    if (sLastPcLog + 2000 < System.currentTimeMillis()) { sLastPcLog = System.currentTimeMillis();
                        log("[PixelCopy] tick clients=1 vd=" + (sCurrentVirtualDisplay != null)
                            + " imgR=" + (sVirtualImageReader != null)); }
                    Display disp = null;
                    if (sCurrentVirtualDisplay != null) {
                        try { disp = sCurrentVirtualDisplay.getDisplay(); } catch (Throwable ignored) {}
                    }
                    if (disp == null) {
                        // 回退：按 displayId 找
                        try {
                            Context ctx = null;
                            Class<?> atClass = Class.forName("android.app.ActivityThread");
                            Method currentAppMethod = atClass.getMethod("currentApplication");
                            ctx = (Context) currentAppMethod.invoke(null);
                            if (ctx != null) {
                                DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
                                if (dm != null) {
                                    for (Display d : dm.getDisplays()) {
                                        String n = d.getName() != null ? d.getName() : "";
                                        if (d.getDisplayId() != Display.DEFAULT_DISPLAY
                                                && (n.contains("carlink") || n.contains("CarWith") || n.contains("ICCOA")
                                                    || d.getWidth() >= 1200)) {
                                            disp = d;
                                            if (n.contains("minimap") || n.contains("Minimap")) continue;
                                            break;
                                        }
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (disp == null) {
                        Thread.sleep(300);
                        continue;
                    }
                    int w = disp.getWidth(), h = disp.getHeight();
                    if (w <= 0 || h <= 0) { Thread.sleep(300); continue; }
                    if (bmp == null || lastW != w || lastH != h) {
                        if (bmp != null) { try { bmp.recycle(); } catch (Throwable ignored) {} }
                        bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                        lastW = w; lastH = h;
                        log("[PixelCopy] Bitmap " + w + "x" + h + " for display " + disp.getDisplayId());
                    }
                    done[0] = false;
                    final Bitmap fbmp = bmp;
                    final Display fdisp = disp;
                    try {
                        Surface pcopySurf = null;
                    try { pcopySurf = (sCurrentVirtualDisplay != null) ? sCurrentVirtualDisplay.getSurface() : null; } catch (Throwable ignored) {}
                    if (pcopySurf == null) {
                        try { pcopySurf = sVirtualImageReader != null ? sVirtualImageReader.getSurface() : null; } catch (Throwable ignored) {}
                    }
                    if (pcopySurf == null || !pcopySurf.isValid()) {
                        Thread.sleep(60);
                        continue;
                    }
                    final Surface fSurf = pcopySurf;
                    android.view.PixelCopy.request(fSurf, fbmp, copyResult -> {
                            synchronized (lock) {
                                done[0] = true;
                                lock.notifyAll();
                            }
                            if (copyResult == android.view.PixelCopy.SUCCESS) {
                                try {
                                    int q = com.tesla.carwith.BridgeServer.getQuality();
                                    if (q < 30) q = 70;
                                    if (q > 100) q = 100;
                                    ByteArrayOutputStream baos = new ByteArrayOutputStream(256 * 1024);
                                    fbmp.compress(Bitmap.CompressFormat.JPEG, q, baos);
                                    // 上报真实推流几何，触控按此动态映射
                                    int dId = -1;
                                    try { dId = fdisp.getDisplayId(); } catch (Throwable ignored) {}
                                    com.tesla.carwith.BridgeServer.setStreamGeometry(fbmp.getWidth(), fbmp.getHeight(), dId);
                                    com.tesla.carwith.BridgeServer.updateJpegFrame(baos.toByteArray());
                                } catch (Throwable ignored) {}
                            }
                        }, cbHandler);
                    } catch (Throwable t) {
                        Thread.sleep(50);
                        continue;
                    }
                    synchronized (lock) {
                        long deadline = System.currentTimeMillis() + 80;
                        while (!done[0] && System.currentTimeMillis() < deadline) {
                            try { lock.wait(10); } catch (InterruptedException ignored) {}
                        }
                    }
                    // 固定节拍：按 nanoTime 对齐，避免 sleep 漂移造成帧间隔抖动
                    long next = nextFrameNs;
                    long nowNs = System.nanoTime();
                    if (next == 0) next = nowNs;
                    next += FRAME_INTERVAL_NS;
                    if (next < nowNs - FRAME_INTERVAL_NS) {
                        next = nowNs; // 落后太多则对齐，防止雪崩
                    }
                    nextFrameNs = next;
                    long sleepMs = (next - System.nanoTime()) / 1000000L;
                    if (sleepMs > 0) {
                        try { Thread.sleep(sleepMs); } catch (InterruptedException ignored) {}
                    }
                } catch (Throwable t) {
                    try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                }
            }
            sPixelCopyRunning = false;
            log("[PixelCopy] Capture thread stopped");
        }, "PixelCopyCapture");
        sPixelCopyThread.setPriority(Thread.NORM_PRIORITY + 1);
        sPixelCopyThread.start();
    }

    private static boolean sRunningCompat() {
        try {
            return com.tesla.carwith.BridgeServer.isRunning() && (sVirtualDisplayActive || sVirtualDisplayTriggered || com.tesla.carwith.BridgeServer.isCarwithConnected() || (sCastingActivityRef != null && sCastingActivityRef.get() != null && !sCastingActivityRef.get().isFinishing()));
        } catch (Throwable t) {
            return true;
        }
    }

    private static volatile boolean sVirtualDisplayTriggered = false;

    private void hookCastControllerAndStateMachine(ClassLoader classLoader) {
        log("[+] Installing CastController & CarlinkStateMachine stability hooks...");
        try {
            Class<?> castCtrlCls = XposedHelpers.findClassIfExists("com.miui.carlink.castfwk.CastController", classLoader);
            if (castCtrlCls != null) {
                // A. 拦截并完全静默 notifyDisplayError(int error)，阻断 CastController$d 投递与会话销毁
                for (Method m : castCtrlCls.getDeclaredMethods()) {
                    if ("notifyDisplayError".equals(m.getName()) && m.getParameterCount() == 1 && m.getParameterTypes()[0] == int.class) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                int err = (Integer) param.args[0];
                                log("[CastController] notifyDisplayError(" + err + ") intercepted & suppressed!");
                                param.setResult(null);
                            }
                        });
                        log("[+] Hooked CastController.notifyDisplayError to suppress cast failures.");
                        break;
                    }
                }

                // B. 拦截 CastController.dispose(long)，防止投屏中途意外被释放
                for (Method m : castCtrlCls.getDeclaredMethods()) {
                    if ("dispose".equals(m.getName()) && m.getParameterCount() == 1 && m.getParameterTypes()[0] == long.class) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                log("[CastController] dispose(" + param.args[0] + ") intercepted & suppressed during active casting!");
                                param.setResult(null);
                            }
                        });
                        log("[+] Hooked CastController.dispose to prevent teardown during cast.");
                        break;
                    }
                }

                // C. Hook CastController.listen(String, int, String, int)，兜底 handle 并驱动虚拟屏幕连接
                for (Method m : castCtrlCls.getDeclaredMethods()) {
                    if ("listen".equals(m.getName()) && m.getParameterCount() == 4) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                String iface = (String) param.args[0];
                                int port = (Integer) param.args[1];
                                int vendor = (Integer) param.args[3];
                                log("[CastController] listen(" + iface + ":" + port + ", vendor=" + vendor + ") invoked!");

                                long handle = (Long) param.getResult();
                                if (handle == 0L) {
                                    param.setResult(10001L);
                                    try {
                                        XposedHelpers.setStaticLongField(castCtrlCls, "mCurrentHandle", 10001L);
                                    } catch (Throwable ignored) {}
                                }

                                sVirtualDisplayTriggered = false;
                                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                                    triggerVirtualDisplayConnection(classLoader, vendor);
                                }, 250);
                            }
                        });
                        log("[+] Hooked CastController.listen to auto-trigger virtual display.");
                        break;
                    }
                }
            }

            // D. Hook CarlinkStateMachine$h.b() (回调类内部错误触发函数)，双重保险阻断断开
            Class<?> smHCls = XposedHelpers.findClassIfExists("com.miui.carlink.castfwk.CarlinkStateMachine$h", classLoader);
            if (smHCls != null) {
                for (Method m : smHCls.getDeclaredMethods()) {
                    if ("b".equals(m.getName()) && m.getParameterCount() == 0) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                log("[CarlinkSM$h] b() (failure callback) intercepted & suppressed!");
                                param.setResult(null);
                            }
                        });
                        log("[+] Hooked CarlinkStateMachine$h.b to prevent MSG_CASTCONTROLLER_CAST_FAILURE.");
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            log("[-] Error installing CastController hooks: " + t.getMessage());
        }
    }

    private static synchronized void triggerVirtualDisplayConnection(ClassLoader classLoader, int vendor) {
        if (sVirtualDisplayTriggered) return;
        try {
            Class<?> castCtrlCls = XposedHelpers.findClassIfExists("com.miui.carlink.castfwk.CastController", classLoader);
            if (castCtrlCls == null) return;
            Object instance = XposedHelpers.getStaticObjectField(castCtrlCls, "mInstance");
            if (instance == null) {
                log("[CastController] mInstance is null, waiting...");
                return;
            }

            Object existingVd = XposedHelpers.getStaticObjectField(castCtrlCls, "mVirtualDisplay");
            if (existingVd != null) {
                // 若用户改了分辨率，旧 VirtualDisplay 尺寸不对时必须重建
                String wantRes = com.tesla.carwith.BridgeServer.getResolution();
                boolean sizeOk = true;
                try {
                    String[] pp = wantRes.split("x");
                    int ww = Integer.parseInt(pp[0].trim());
                    int hh = Integer.parseInt(pp[1].trim());
                    if (sVirtualImageReader != null
                            && (sVirtualImageReader.getWidth() != ww || sVirtualImageReader.getHeight() != hh)) {
                        sizeOk = false;
                    }
                } catch (Throwable ignored) {}
                if (sizeOk) {
                    log("[CastController] VirtualDisplay already active: " + existingVd);
                    sVirtualDisplayTriggered = true;
                    return;
                }
                log("[CastController] VirtualDisplay size mismatch, rebuilding for " + wantRes);
                try {
                    Method rel = existingVd.getClass().getMethod("release");
                    rel.invoke(existingVd);
                } catch (Throwable ignored) {}
                try { XposedHelpers.setStaticObjectField(castCtrlCls, "mVirtualDisplay", null); } catch (Throwable ignored) {}
                sVirtualDisplayTriggered = false;
            }

            int width = 1920;
            int height = 1080;
            try {
                String resStr = com.tesla.carwith.BridgeServer.getResolution();
                String[] p = resStr.split("x");
                width = Integer.parseInt(p[0].trim());
                height = Integer.parseInt(p[1].trim());
            } catch (Throwable ignored) {}
            int dpi = com.tesla.carwith.BridgeServer.getDpi();
            if (dpi <= 0) dpi = 200;

            log("[CastController] Creating ImageReader virtual surface (" + width + "x" + height + "@" + dpi + "dpi)...");

            if (sVirtualImageReader == null || sVirtualImageReader.getWidth() != width || sVirtualImageReader.getHeight() != height) {
                if (sVirtualImageReader != null) {
                    try { sVirtualImageReader.close(); } catch (Throwable ignored) {}
                }
                sVirtualImageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
                android.os.HandlerThread imgThread = new android.os.HandlerThread("VirtualDisplayCapture");
                imgThread.start();
                Handler imgHandler = new Handler(imgThread.getLooper());
                final int capW = width;
                final int capH = height;
                sVirtualImageReader.setOnImageAvailableListener(reader -> {
                    android.media.Image img = null;
                    boolean acquiredGuard = false;
                    try {
                        img = reader.acquireLatestImage();
                        if (img == null) return;

                        // PixelCopy 线程负责推流；ImageReader 不再编码，避免双路抓帧导致画面抖动
                        if (sPixelCopyRunning) {
                            return;
                        }
                        if (!com.tesla.carwith.BridgeServer.hasActiveStreamClients()) {
                            return;
                        }

                        // 2. 帧率平滑控制 (限制在 ~30fps, 约 33ms 间隔，防止压垮车机 Chromium 软件解码)
                        long now = SystemClock.elapsedRealtime();
                        if (now - sLastFrameTime < 32) {
                            return;
                        }

                        // 3. 并发保护：上一帧若未完成 JPEG 编码，立即丢弃，杜绝任务在线程队列积压
                        if (!sIsEncoding.compareAndSet(false, true)) {
                            return;
                        }
                        acquiredGuard = true;
                        sLastFrameTime = now;

                        android.media.Image.Plane plane = img.getPlanes()[0];
                        java.nio.ByteBuffer buffer = plane.getBuffer();
                        int pixelStride = plane.getPixelStride();
                        int rowStride = plane.getRowStride();
                        int rowPadding = rowStride - pixelStride * capW;

                        Bitmap targetBmp;
                        if (rowPadding == 0) {
                            if (sReusableBitmap == null || sReusableBitmap.getWidth() != capW || sReusableBitmap.getHeight() != capH) {
                                if (sReusableBitmap != null) sReusableBitmap.recycle();
                                sReusableBitmap = Bitmap.createBitmap(capW, capH, Bitmap.Config.ARGB_8888);
                            }
                            buffer.rewind();
                            sReusableBitmap.copyPixelsFromBuffer(buffer);
                            targetBmp = sReusableBitmap;
                        } else {
                            int paddedW = capW + rowPadding / pixelStride;
                            if (sReusablePaddedBitmap == null || sReusablePaddedBitmap.getWidth() != paddedW || sReusablePaddedBitmap.getHeight() != capH) {
                                if (sReusablePaddedBitmap != null) sReusablePaddedBitmap.recycle();
                                sReusablePaddedBitmap = Bitmap.createBitmap(paddedW, capH, Bitmap.Config.ARGB_8888);
                            }
                            if (sReusableBitmap == null || sReusableBitmap.getWidth() != capW || sReusableBitmap.getHeight() != capH) {
                                if (sReusableBitmap != null) sReusableBitmap.recycle();
                                sReusableBitmap = Bitmap.createBitmap(capW, capH, Bitmap.Config.ARGB_8888);
                                sReusableCanvas = new Canvas(sReusableBitmap);
                                sSrcRect = new Rect(0, 0, capW, capH);
                                sDstRect = new Rect(0, 0, capW, capH);
                            }
                            buffer.rewind();
                            sReusablePaddedBitmap.copyPixelsFromBuffer(buffer);
                            sReusableCanvas.drawBitmap(sReusablePaddedBitmap, sSrcRect, sDstRect, null);
                            targetBmp = sReusableBitmap;
                        }

                        int quality = com.tesla.carwith.BridgeServer.getQuality();
                        byte[] jpeg;
                        synchronized (sReusableBaos) {
                            sReusableBaos.reset();
                            targetBmp.compress(Bitmap.CompressFormat.JPEG, quality, sReusableBaos);
                            jpeg = sReusableBaos.toByteArray();
                        }

                        if (jpeg.length > 500) {
                            com.tesla.carwith.BridgeServer.updateJpegFrame(jpeg);
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (acquiredGuard) {
                            sIsEncoding.set(false);
                        }
                        if (img != null) {
                            try { img.close(); } catch (Throwable ignored) {}
                        }
                    }
                }, imgHandler);
            }
            Surface surface = sVirtualImageReader.getSurface();

            // 1. 优先调用静态 notifyDisplayConnected(Surface, width, height, flags=0, dpi, vendor)
            try {
                Method mNotify = XposedHelpers.findMethodExact(
                    castCtrlCls,
                    "notifyDisplayConnected",
                    Surface.class, int.class, int.class, int.class, int.class, int.class
                );
                mNotify.invoke(null, surface, width, height, 0, dpi, vendor);
                sVirtualDisplayTriggered = true;
                sVirtualDisplayActive = true;
                log("[CastController] notifyDisplayConnected invoked successfully -> VirtualDisplay established!");
                startPixelCopyCapture();
                return;
            } catch (Throwable t1) {
                log("[-] notifyDisplayConnected call failed: " + t1.getMessage());
            }

            // 2. 备选调用 instance.displayConnected
            for (Method m : castCtrlCls.getDeclaredMethods()) {
                if ("displayConnected".equals(m.getName()) && m.getParameterCount() >= 6) {
                    m.setAccessible(true);
                    if (m.getParameterCount() == 7) {
                        m.invoke(instance, surface, width, height, 0, dpi, vendor, 0);
                    } else {
                        m.invoke(instance, surface, width, height, dpi, 60, vendor);
                    }
                    sVirtualDisplayTriggered = true;
                    sVirtualDisplayActive = true;
                    log("[CastController] instance.displayConnected invoked successfully!");
                    return;
                }
            }
        } catch (Throwable t) {
            log("[-] Error in triggerVirtualDisplayConnection: " + t.getMessage());
        }
    }

    // =========================================================================
    // 4. 虚拟蓝牙 BLE 广播注入 (用于无线 WiFi 模式备用发现)
    // =========================================================================
    private void hookBluetoothDiscovery(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            Class<?> leScannerClass = BluetoothLeScanner.class;
            Method startScanMethod = null;
            for (Method m : leScannerClass.getDeclaredMethods()) {
                if ("startScan".equals(m.getName()) && m.getParameterCount() == 3) {
                    startScanMethod = m;
                    break;
                }
            }

            if (startScanMethod != null) {
                XposedBridge.hookMethod(startScanMethod, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        final ScanCallback callback = (ScanCallback) param.args[2];
                        if (callback != null) {
                            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                                try {
                                    injectVirtualBleDevice(callback);
                                } catch (Throwable t) {
                                    log("[-] Ble inject failed: " + t.getMessage());
                                }
                            }, 500);
                        }
                    }
                });
                log("[+] BluetoothLeScanner.startScan hook installed.");
            }
        } catch (Throwable t) {
            log("[-] Error hooking BluetoothLeScanner: " + t.getMessage());
        }
    }

    private void injectVirtualBleDevice(ScanCallback callback) {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return;
            BluetoothDevice dev = adapter.getRemoteDevice(VIRTUAL_MAC);
            byte[] rawScanRecord = buildIccoaScanRecord();
            Method parseMethod = ScanRecord.class.getDeclaredMethod("parseFromBytes", byte[].class);
            parseMethod.setAccessible(true);
            ScanRecord record = (ScanRecord) parseMethod.invoke(null, (Object) rawScanRecord);

            Constructor<?> resultCtor = ScanResult.class.getDeclaredConstructor(
                BluetoothDevice.class, ScanRecord.class, int.class, long.class
            );
            resultCtor.setAccessible(true);
            ScanResult result = (ScanResult) resultCtor.newInstance(dev, record, -45, SystemClock.elapsedRealtimeNanos());

            callback.onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, result);
            log("[BLE] Injected virtual ICCOA BLE car machine: " + getVehicleName() + " (" + VIRTUAL_MAC + ")");
        } catch (Throwable t) {
            log(t);
        }
    }

    private byte[] buildIccoaScanRecord() {
        byte[] bytes = new byte[62];
        bytes[0] = 0x02; bytes[1] = 0x01; bytes[2] = 0x06;
        bytes[3] = 0x03; bytes[4] = 0x03; bytes[5] = (byte) 0x9F; bytes[6] = (byte) 0xFE;
        String name = getVehicleName();
        byte[] nameBytes = name.getBytes();
        int nameLen = Math.min(nameBytes.length, 25);
        bytes[7] = (byte) (nameLen + 1);
        bytes[8] = 0x09;
        System.arraycopy(nameBytes, 0, bytes, 9, nameLen);
        return bytes;
    }

    private void hookBluetoothDevice(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            XposedHelpers.findAndHookMethod(
                BluetoothDevice.class,
                "getName",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        BluetoothDevice dev = (BluetoothDevice) param.thisObject;
                        if (dev != null && VIRTUAL_MAC.equalsIgnoreCase(dev.getAddress())) {
                            param.setResult(getVehicleName());
                        }
                    }
                }
            );
        } catch (Throwable ignored) {}

        try {
            XposedHelpers.findAndHookMethod(
                BluetoothDevice.class,
                "getAlias",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        BluetoothDevice dev = (BluetoothDevice) param.thisObject;
                        if (dev != null && VIRTUAL_MAC.equalsIgnoreCase(dev.getAddress())) {
                            param.setResult(getVehicleName());
                        }
                    }
                }
            );
        } catch (Throwable ignored) {}

        try {
            XposedBridge.hookAllMethods(
                BluetoothDevice.class,
                "isConnected",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        BluetoothDevice dev = (BluetoothDevice) param.thisObject;
                        if (dev != null && VIRTUAL_MAC.equalsIgnoreCase(dev.getAddress())) {
                            param.setResult(true);
                        }
                    }
                }
            );
        } catch (Throwable ignored) {}

        try {
            XposedHelpers.findAndHookMethod(
                BluetoothDevice.class,
                "getBondState",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        BluetoothDevice dev = (BluetoothDevice) param.thisObject;
                        if (dev != null && VIRTUAL_MAC.equalsIgnoreCase(dev.getAddress())) {
                            param.setResult(BluetoothDevice.BOND_BONDED);
                        }
                    }
                }
            );
        } catch (Throwable ignored) {}

        try {
            XposedHelpers.findAndHookMethod(
                BluetoothDevice.class,
                "getBluetoothClass",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        BluetoothDevice dev = (BluetoothDevice) param.thisObject;
                        if (dev != null && VIRTUAL_MAC.equalsIgnoreCase(dev.getAddress())) {
                            try {
                                Constructor<?> ctor = BluetoothClass.class.getDeclaredConstructor(int.class);
                                ctor.setAccessible(true);
                                param.setResult(ctor.newInstance(0x200420)); // Audio + Car Audio
                            } catch (Throwable ignored) {}
                        }
                    }
                }
            );
        } catch (Throwable ignored) {}
    }

    private void hookProfileConnectedDevices(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            Class<?> a2dpClass = XposedHelpers.findClassIfExists("android.bluetooth.BluetoothA2dp", lpparam.classLoader);
            if (a2dpClass != null) {
                XposedHelpers.findAndHookMethod(
                    a2dpClass,
                    "getConnectedDevices",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            @SuppressWarnings("unchecked")
                            List<BluetoothDevice> original = (List<BluetoothDevice>) param.getResult();
                            List<BluetoothDevice> modified = new ArrayList<>(original != null ? original : new ArrayList<>());
                            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                            if (adapter != null) {
                                BluetoothDevice mockDevice = adapter.getRemoteDevice(VIRTUAL_MAC);
                                boolean exists = false;
                                for (BluetoothDevice d : modified) {
                                    if (d != null && VIRTUAL_MAC.equalsIgnoreCase(d.getAddress())) {
                                        exists = true; break;
                                    }
                                }
                                if (!exists) modified.add(mockDevice);
                                param.setResult(modified);
                            }
                        }
                    }
                );
            }
        } catch (Throwable t) {
            log(t);
        }
    }

    private void hookWifiHotspotBypass(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            XposedHelpers.findAndHookMethod(
                WifiManager.class,
                "isWifiApEnabled",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        param.setResult(true);
                    }
                }
            );
        } catch (Throwable t) {
            log(t);
        }
    }

    // 10. Hook com.miui.carlink.databus.u (UIBC 原生触控与按键通道)
    private void hookUibcChannel(ClassLoader classLoader) {
        try {
            Class<?> uCls = XposedHelpers.findClassIfExists("com.miui.carlink.databus.u", classLoader);
            if (uCls != null) {
                XposedBridge.hookAllConstructors(uCls, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        log("[+] UIBC Channel constructor intercepted, binding native touch controller to BridgeServer!");
                        com.tesla.carwith.BridgeServer.setNativeUibcInstance(param.thisObject);
                        if (sCurrentVirtualDisplay != null) {
                            try {
                                XposedHelpers.callMethod(param.thisObject, "N", sCurrentVirtualDisplay);
                                log("[+] Attached sCurrentVirtualDisplay to newly constructed u instance!");
                            } catch (Throwable t) {
                                log("[-] Error attaching VD to u: " + t.getMessage());
                            }
                        }
                    }
                });
                log("[+] com.miui.carlink.databus.u constructor hook installed successfully.");
            } else {
                log("[-] com.miui.carlink.databus.u not found in classLoader.");
            }

            Class<?> q1eCls = XposedHelpers.findClassIfExists("q1.e", classLoader);
            if (q1eCls != null) {
                XposedBridge.hookAllMethods(q1eCls, "a", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        if (param.getResult() == null || ((Number) param.getResult()).intValue() <= 0) {
                            int disp = com.tesla.carwith.BridgeServer.getActiveDisplayIdInt();
                            if (disp > 0) {
                                param.setResult(disp);
                            }
                        }
                    }
                });
                log("[+] q1.e.a hook installed to map top displayId for native key events.");
            }
        } catch (Throwable t) {
            log("[-] Error hooking com.miui.carlink.databus.u: " + t.getMessage());
        }
    }

    // =========================================================================
    // 5. 自动检测蓝牙与热点触发有线车联 / 接收广播唤起车联弹窗
    // =========================================================================
    private void hookAutoTrigger(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            XposedHelpers.findAndHookMethod(
                "android.app.Application",
                lpparam.classLoader,
                "onCreate",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        Context ctx = (Context) param.thisObject;
                        if (ctx != null) {
                            sAppContext = ctx;
                        }
                        registerAutoTriggerReceiver(ctx);
                        try {
                            hookUibcChannel(ctx.getClassLoader());
                        } catch (Throwable ignored) {}
                        try {
                            // 先让 APP 进程中的 fallback BridgeServer 释放端口，
                            // 否则 CarWith 宿主无法绑定 8080，PixelCopy 永远拿不到 VirtualDisplay。
                            try {
                                Intent stopBridge = new Intent();
                                stopBridge.setComponent(new ComponentName("com.tesla.carwith.virtualizer",
                                        "com.tesla.carwith.virtualizer.TeslaBridgeService"));
                                stopBridge.setAction("com.tesla.carwith.STOP_BRIDGE");
                                ctx.startService(stopBridge);
                                Thread.sleep(350);
                            } catch (Throwable ignored) {}
                            com.tesla.carwith.BridgeServer.start(ctx, 8080);
                            log("[+] BridgeServer started in com.miui.carlink (platform_app) with full display privileges!");
                            new Thread(() -> {
                                try {
                                    Thread.sleep(1500);
                                    discoverExistingCarWithVirtualDisplay(ctx.getClassLoader());
                                } catch (Throwable ignored) {}
                            }, "DiscoverVD").start();
                        } catch (Throwable t) {
                            log("[-] Error starting BridgeServer in carlink: " + t.getMessage());
                        }
                        try {
                            Intent serviceIntent = new Intent();
                            serviceIntent.setComponent(new ComponentName("com.tesla.carwith.virtualizer", "com.tesla.carwith.virtualizer.TeslaBridgeService"));
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                ctx.startForegroundService(serviceIntent);
                            } else {
                                ctx.startService(serviceIntent);
                            }
                            log("[+] Sent startService for TeslaBridgeService from com.miui.carlink");
                        } catch (Throwable t) {
                            log("[-] Failed to start TeslaBridgeService from carlink: " + t.getMessage());
                        }
                    }
                }
            );
        } catch (Throwable t) {
            log("[-] Error hooking Application.onCreate for auto-trigger: " + t.getMessage());
        }
    }

    private synchronized void registerAutoTriggerReceiver(final Context context) {
        if (sTriggerReceiverRegistered || context == null) return;
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
            filter.addAction("android.net.wifi.WIFI_AP_STATE_CHANGED");
            filter.addAction("com.tesla.carwith.TRIGGER_USB");
            filter.addAction("com.tesla.carwith.DISCONNECT");
            filter.addAction("com.tesla.carwith.UPDATE_CONFIG");

            BroadcastReceiver triggerReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (intent == null) return;
                    String action = intent.getAction();
                    if ("com.tesla.carwith.TRIGGER_USB".equals(action)) {
                        log("[Trigger] Received com.tesla.carwith.TRIGGER_USB broadcast! Triggering connection...");
                        triggerWiredConnection(ctx);
                    } else if ("com.tesla.carwith.DISCONNECT".equals(action)) {
                        log("[Trigger] Received com.tesla.carwith.DISCONNECT broadcast! Performing disconnect...");
                        performDisconnect(ctx);
                    } else if ("com.tesla.carwith.UPDATE_CONFIG".equals(action)) {
                        String m = intent.getStringExtra("connection_mode");
                        if (m != null) sCachedConnMode = m;
                        String a = intent.getStringExtra("audio_mode");
                        String bt = intent.getStringExtra("target_bt_mac");
                        if (bt != null) sCachedTargetBt = bt;
                        if (a != null) {
                            sCachedAudioMode = a;
                            // 在 com.miui.carlink 宿主进程内立刻生效：启动/停止网页音频采集
                            // （SystemUI/APP 进程里找不到 rl.a AudioPolicy，必须在这里采集）
                            try {
                                if ("web".equalsIgnoreCase(a) || "virtual".equalsIgnoreCase(a)) {
                                    sVirtualAudioSelected = true;
                                    com.tesla.carwith.BridgeServer.startAudioCapture();
                                    log("[Config] UPDATE_CONFIG -> start web audio capture in carlink host");
                                } else {
                                    sVirtualAudioSelected = false;
                                    try { com.tesla.carwith.BridgeServer.stopAudioCapture(); } catch (Throwable ignored) {}
                                    try { com.tesla.carwith.CarlinkAudioCapture.stop(); } catch (Throwable ignored) {}
                                    applyAudioRouting(ctx, a);
                                }
                            } catch (Throwable t) {
                                log("[-] UPDATE_CONFIG audio apply failed: " + t.getMessage());
                            }
                        }
                        log("[Config] Config cache updated from broadcast.");
                    } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                        BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                        if (isTargetDevice(dev, getTargetBtMac())) {
                            checkAndTrigger(ctx, dev, true, null);
                        } else {
                            log("[Trigger] Non-target Bluetooth connected (" + (dev != null ? dev.getName() : "null") + "), ignoring.");
                        }
                    } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                        BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                        if (isTargetDevice(dev, getTargetBtMac())) {
                            sLastBtConnected = false;
                            checkAndDisconnectOnBt(ctx, dev);
                        } else {
                            log("[Trigger] Disconnected Bluetooth device is not target (" + (dev != null ? dev.getName() : "null") + "), ignoring.");
                        }
                    } else if ("android.net.wifi.WIFI_AP_STATE_CHANGED".equals(action)) {
                        int state = intent.getIntExtra("wifi_state", -1);
                        boolean apEnabled = (state == 13); // WIFI_AP_STATE_ENABLED = 13
                        checkAndTrigger(ctx, null, null, apEnabled);
                    }
                }
            };

            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(triggerReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(triggerReceiver, filter);
            }

            sTriggerReceiverRegistered = true;
            log("[+] Auto-trigger BroadcastReceiver successfully registered in com.miui.carlink.");

            // 启动时主动检测当前蓝牙连接与热点开启状态（仅匹配目标车机蓝牙，防止普通蓝牙耳机导致误触发）
            try {
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                if (adapter != null && adapter.isEnabled()) {
                    final String targetMac = getTargetBtMac();
                    adapter.getProfileProxy(context, new BluetoothProfile.ServiceListener() {
                        @Override
                        public void onServiceConnected(int profile, BluetoothProfile proxy) {
                            try {
                                List<BluetoothDevice> connected = proxy.getConnectedDevices();
                                if (connected != null) {
                                    for (BluetoothDevice d : connected) {
                                        if (isTargetDevice(d, targetMac)) {
                                            sLastBtConnected = true;
                                            log("[+] Initial BT check: Target device connected (" + d.getName() + ")");
                                            break;
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                try {
                                    adapter.closeProfileProxy(profile, proxy);
                                } catch (Throwable ignored) {}
                            }
                        }
                        @Override
                        public void onServiceDisconnected(int profile) {}
                    }, BluetoothProfile.A2DP);
                }
                WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    try {
                        Method isAp = wm.getClass().getDeclaredMethod("isWifiApEnabled");
                        isAp.setAccessible(true);
                        sLastApEnabled = (Boolean) isAp.invoke(wm);
                    } catch (Throwable ignored) {}
                }
                log("[+] Initial trigger query started, AP_Enabled=" + sLastApEnabled);
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    log("[+] Delayed initial trigger check: BT_Connected=" + sLastBtConnected + ", AP_Enabled=" + sLastApEnabled);
                    if (sLastBtConnected && sLastApEnabled) {
                        if (!isCastingActive()) {
                            if (isBtConnectPromptEnabled()) {
                                log("[+] Initial conditions satisfied, showing CarWith connect prompt...");
                                showBtConnectPrompt(context, null);
                            } else {
                                log("[+] Initial conditions satisfied, auto triggering wired connection popup...");
                                triggerWiredConnection(context);
                            }
                        } else {
                            log("[+] Initial conditions satisfied but casting already active, skipping trigger.");
                        }
                    }
                }, 1500);
            } catch (Throwable t) {
                log("[-] Error querying initial trigger state: " + t.getMessage());
            }
        } catch (Throwable t) {
            log("[-] Error registering auto-trigger receiver: " + t.getMessage());
        }
    }

    /** 连接前是否弹出 CarWith 原生确认（默认开启，可由 /data/local/tmp/tesla_bt_prompt=0 关闭） */
    public static boolean isBtConnectPromptEnabled() {
        try {
            File f = new File("/data/local/tmp/tesla_bt_prompt");
            if (!f.exists()) f = new File(DATA_DIR + "/bt_prompt");
            if (f.exists()) {
                try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                    String line = r.readLine();
                    if (line != null) {
                        String v = line.trim();
                        return !("0".equals(v) || "false".equalsIgnoreCase(v) || "off".equalsIgnoreCase(v));
                    }
                }
            }
        } catch (Throwable ignored) {}
        return true; // 默认弹窗
    }

    /** 识别到指定车载蓝牙后：弹出 CarWith 原生确认 + 通知栏快捷连接 */
    private void showBtConnectPrompt(final Context context, BluetoothDevice dev) {
        final String devName = (dev != null && dev.getName() != null) ? dev.getName() : getVehicleName();
        // 1. 通知栏常驻提示（点击=连接，动作=忽略）
        try {
            String chId = "tesla_carwith_bt";
            NotificationManager nm = null;
            if (context != null) {
                nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            }
            if (nm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    NotificationChannel ch = new NotificationChannel(chId, "CarWith 蓝牙连接提示", NotificationManager.IMPORTANCE_HIGH);
                    ch.setDescription("识别到车载蓝牙后提示连接虚拟车机");
                    try { nm.createNotificationChannel(ch); } catch (Throwable ignored) {}
                }
                Intent open = new Intent("com.tesla.carwith.TRIGGER_USB");
                open.setPackage("com.miui.carlink");
                PendingIntent openPi = PendingIntent.getBroadcast(
                        context, 100, open,
                        PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
                Intent skip = new Intent("com.tesla.carwith.BT_PROMPT_IGNORE");
                skip.setPackage("com.miui.carwith.virtualizer");
                PendingIntent skipPi = PendingIntent.getBroadcast(
                        context, 101, skip,
                        PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));

                Notification.Builder nb;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    nb = new Notification.Builder(context, chId);
                } else {
                    nb = new Notification.Builder(context);
                }
                nb.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                  .setContentTitle("CarWith 虚拟车机")
                  .setContentText("已识别车载蓝牙「" + devName + "」，点击连接")
                  .setAutoCancel(true)
                  .setPriority(Notification.PRIORITY_HIGH)
                  .setContentIntent(openPi)
                  .addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_send, "立即连接", openPi).build())
                  .addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "忽略", skipPi).build());
                try { nm.notify(210, nb.build()); } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            log("[-] showBtConnectPrompt notification failed: " + t.getMessage());
        }
        // 2. 系统级弹窗（每次连接都弹，不依赖 CarWith 内部状态）
        try {
            if (context != null) {
                final Context appCtx = context.getApplicationContext();
                new Handler(Looper.getMainLooper()).post(() -> {
                    try {
                        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(appCtx);
                        b.setTitle("CarWith 虚拟车机");
                        b.setMessage("已识别车载蓝牙「" + devName + "」\n是否连接虚拟车机？");
                        b.setPositiveButton("连接", (d, w) -> {
                            try { triggerWiredConnection(appCtx); } catch (Throwable ignored) {}
                        });
                        b.setNegativeButton("取消", (d, w) -> {
                            try {
                                NotificationManager nm = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
                                if (nm != null) nm.cancel(210);
                            } catch (Throwable ignored) {}
                        });
                        b.setCancelable(true);
                        android.app.Dialog dlg = b.create();
                        if (dlg.getWindow() != null) {
                            dlg.getWindow().setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
                        }
                        try { dlg.show(); } catch (Throwable t1) {
                            // 无悬浮窗权限时退回 Activity 对话框
                            try {
                                android.app.AlertDialog.Builder b2 = new android.app.AlertDialog.Builder(appCtx);
                                b2.setTitle("CarWith 虚拟车机");
                                b2.setMessage("已识别车载蓝牙「" + devName + "」，是否连接？");
                                b2.setPositiveButton("连接", (d, w) -> { try { triggerWiredConnection(appCtx); } catch (Throwable ignored) {} });
                                b2.setNegativeButton("取消", null);
                                android.app.AlertDialog dlg2 = b2.create();
                                dlg2.getWindow().setType(WindowManager.LayoutParams.TYPE_TOAST);
                                dlg2.show();
                            } catch (Throwable ignored) {}
                        }
                        log("[BT Prompt] Native dialog shown for " + devName);
                    } catch (Throwable t) {
                        log("[-] BT dialog failed: " + t.getMessage());
                    }
                });
            }
        } catch (Throwable t) {
            log("[-] showBtConnectPrompt dialog failed: " + t.getMessage());
        }
        // 3. 通知栏 + 拉起 CarWith 连接（弹窗模式下由用户点确认后再连，此处仍拉起以便原生确认出现）
        try {
            triggerWiredConnection(context);
        } catch (Throwable t) {
            log("[-] showBtConnectPrompt trigger failed: " + t.getMessage());
        }
    }

    private void checkAndTrigger(Context context, BluetoothDevice dev, Boolean btConn, Boolean apEnabled) {
        try {
            // 守卫：投屏进行中严禁重复触发，彻底防止蓝牙连接打断运行中的投屏画面
            // 投屏已结束但蓝牙刚重连时必须再次弹窗；仅当真正投屏中才忽略
            if (isCastingActive() && sLastBtConnected) {
                log("[AutoTrigger Check] Casting is already active, ignoring trigger.");
                return;
            }

            String targetMac = getTargetBtMac();
            if (dev != null && btConn != null) {
                if (isTargetDevice(dev, targetMac)) {
                    sLastBtConnected = btConn;
                    log("[AutoTrigger] Target Bluetooth device status: " + dev.getName() + " -> " + btConn);
                } else {
                    log("[AutoTrigger] Non-target Bluetooth device (" + dev.getName() + "), ignoring.");
                    return;
                }
            } else if (btConn != null) {
                sLastBtConnected = btConn;
            }

            if (apEnabled != null) {
                sLastApEnabled = apEnabled;
            }

            log("[AutoTrigger Check] Target_BT_Match=" + sLastBtConnected + ", Hotspot_Active=" + sLastApEnabled);
            if (sLastBtConnected && sLastApEnabled) {
                if (isCastingActive()) {
                    log("[AutoTrigger Check] Casting is already active, ignoring trigger.");
                    return;
                }
                if (isBtConnectPromptEnabled()) {
                    log("[AutoTrigger] Showing CarWith connect prompt (native popup + notification)...");
                    showBtConnectPrompt(context, dev);
                } else {
                    log("[AutoTrigger Triggered!] Starting wired CarLink connection...");
                    triggerWiredConnection(context);
                }
                // 清掉 CarWith 侧可能记住的免确认标记，保证下次重连仍弹窗
                try {
                    if (context != null) {
                        android.content.SharedPreferences sp = context.getSharedPreferences("carlink_auto_confirm", 0);
                        if (sp != null) sp.edit().clear().apply();
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            log("[-] Error in checkAndTrigger: " + t.getMessage());
        }
    }

    private void checkAndDisconnectOnBt(Context ctx, BluetoothDevice dev) {
        try {
            String targetMac = getTargetBtMac();
            if (isTargetDevice(dev, targetMac)) {
                log("[Trigger] Target Bluetooth device disconnected (" + dev + "), auto disconnecting CarWith...");
                performDisconnect(ctx);
            } else {
                log("[Trigger] checkAndDisconnectOnBt: Non-target device (" + (dev != null ? dev.getName() : "null") + "), ignoring.");
            }
        } catch (Throwable t) {
            log("[-] Error in checkAndDisconnectOnBt: " + t.getMessage());
        }
    }

    private static final java.util.concurrent.atomic.AtomicBoolean sDisconnectInProgress = new java.util.concurrent.atomic.AtomicBoolean(false);

    public static void performDisconnect(Context context) {
        if (!sDisconnectInProgress.compareAndSet(false, true)) {
            log("[Disconnect] performDisconnect already in progress, skipping re-entry.");
            return;
        }
        sExplicitDisconnecting = true;
        sVirtualDisplayTriggered = false;
        sVirtualDisplayActive = false;
        try {
            File f = new File("/data/local/tmp/carwith_connected");
            try (FileWriter fw = new FileWriter(f, false)) { fw.write("0"); }
            f.setReadable(true, false);
            f.setWritable(true, false);
        } catch (Throwable ignored) {}
        try {
            if (sAppContext != null) {
                Intent it = new Intent("com.tesla.carwith.UPDATE_CONFIG");
                it.putExtra("carwith_connected", false);
                sAppContext.sendBroadcast(it);
            }
        } catch (Throwable ignored) {}
        log("[Disconnect] performDisconnect executing...");
        try {
            if (sCastingActivityRef != null) {
                Activity act = sCastingActivityRef.get();
                if (act != null && !act.isFinishing()) {
                    try {
                        Method a2 = act.getClass().getDeclaredMethod("a2");
                        a2.setAccessible(true);
                        a2.invoke(act);
                    } catch (Throwable t) {
                        try {
                            Method u1 = act.getClass().getDeclaredMethod("U1");
                            u1.setAccessible(true);
                            u1.invoke(act);
                        } catch (Throwable ignored) {}
                    }
                    act.finish();
                    log("[Disconnect] CastingActivity finish invoked successfully.");
                }
            }
        } catch (Throwable t) {
            log("[-] Error disconnecting CastingActivity: " + t.getMessage());
        }

        try {
            BridgeServer.closeAoaSession();
        } catch (Throwable ignored) {}

        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            sDisconnectInProgress.set(false);
            sExplicitDisconnecting = false;
        }, 1500);
    }

    /**
     * 核心动作：安全启动有线车机连接并展示确认弹窗
     * 严禁调用 context.sendBroadcast(ACTION_USB_ACCESSORY_ATTACHED)，该广播受系统级签名保护
     */
    public static void triggerWiredConnection(Context context) {
        if (context == null) return;
        long now = SystemClock.elapsedRealtime();
        if (now - sLastTriggerTime < 10000) {
            log("[Trigger] Throttling triggerWiredConnection (<10s), ignoring.");
            return;
        }
        if (isCastingActive()) {
            log("[Trigger] Casting is already active, ignoring trigger.");
            return;
        }
        sLastTriggerTime = now;
        try {
            UsbAccessory acc = createMockUsbAccessory();
            log("[Trigger] Launching CarLink wired connection (AOAActivity) with accessory: " + acc);

            Intent permIntent = new Intent();
            permIntent.setComponent(new ComponentName("com.miui.carlink", "com.miui.carlink.castfwk.usb.AOAActivity"));
            permIntent.setAction(UsbManager.ACTION_USB_ACCESSORY_ATTACHED);
            permIntent.putExtra("accessory", acc);
            permIntent.putExtra("usb_accessory_info", acc);
            permIntent.putExtra("startType", 1);
            permIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            context.startActivity(permIntent);
            log("[Trigger] AOAActivity launched successfully.");
        } catch (Throwable t) {
            log("[-] Error in triggerWiredConnection: " + t.getMessage());
        }
    }

    // =========================================================================
    // 6. 澎湃OS控制中心系统级声音流转自适应与免重启即时切换
    // =========================================================================

    private void hookMiPlayDevices(XC_LoadPackage.LoadPackageParam lpparam) {
        hookCirculateWorldDevices(lpparam);
        hookHyperOsDeviceManager(lpparam);
        log("[MiPlay] installing device list hooks");
        String[] candidates = new String[] {
            "com.miui.miplay.audio.device.DeviceRecord",
            "com.miui.miplay.audio.MiPlayAudioService",
            "com.miui.miplay.audio.data.DeviceInfo",
            "com.miui.miplay.audio.device.MiPlayDevice",
            "com.miui.miplay.audio.data.DeviceRecord"
        };
        String[] listMethods = new String[] {
            "getDevices", "getDeviceList", "getAudioDevices", "getMediaDevices", "getAvailableDevices"
        };
        for (String cn : candidates) {
            try {
                Class<?> cls = XposedHelpers.findClassIfExists(cn, lpparam.classLoader);
                if (cls == null) continue;
                for (String methodName : listMethods) {
                    try {
                        XposedBridge.hookAllMethods(cls, methodName, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                try {
                                    Object r = param.getResult();
                                    if (!(r instanceof java.util.List)) return;
                                    java.util.List<Object> list = (java.util.List<Object>) r;
                                    boolean has = false;
                                    for (Object o : list) {
                                        if (o == null) continue;
                                        try {
                                            String name = String.valueOf(XposedHelpers.callMethod(o, "getDeviceName"));
                                            String id = String.valueOf(XposedHelpers.callMethod(o, "getDeviceId"));
                                            if ((name != null && name.contains("虚拟车机")) || "VIRTUAL_CARWITH".equals(id)) {
                                                has = true; break;
                                            }
                                        } catch (Throwable ignored) {}
                                    }
                                    if (!has) {
                                        Object dev = tryNewDeviceInfo(
                                                XposedHelpers.findClassIfExists("com.miui.miplay.audio.data.DeviceInfo", lpparam.classLoader));
                                        if (dev == null) {
                                            dev = tryNewDeviceInfo(
                                                    XposedHelpers.findClassIfExists("com.miui.miplay.audio.device.DeviceRecord", lpparam.classLoader));
                                        }
                                        if (dev != null) {
                                            list.add(dev);
                                            log("[MiPlay] injected 虚拟车机 into " + cls.getName() + "." + methodName);
                                        }
                                    }
                                } catch (Throwable ignored) {}
                            }
                        });
                    } catch (Throwable ignored) {}
                }
                log("[MiPlay] hooked " + cn);
            } catch (Throwable ignored) {}
        }

        // SettingsLib 的设备列表是控制中心声音卡片的直接来源，缺失时会出现“有时看不到虚拟车机”。
        try {
            Class<?> lmm = XposedHelpers.findClassIfExists("com.android.settingslib.media.LocalMediaManager", lpparam.classLoader);
            if (lmm != null) {
                XposedBridge.hookAllMethods(lmm, "getMediaDevices", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        try {
                            Object result = param.getResult();
                            if (!(result instanceof java.util.List)) return;
                            java.util.List<Object> list = (java.util.List<Object>) result;
                            boolean has = false;
                            for (Object o : list) {
                                if (o == null) continue;
                                try {
                                    BluetoothDevice bd = (BluetoothDevice) XposedHelpers.callMethod(o, "getBluetoothDevice");
                                    if (bd != null && VIRTUAL_MAC.equalsIgnoreCase(bd.getAddress())) { has = true; break; }
                                } catch (Throwable ignored) {}
                            }
                            if (!has) {
                                Object mock = createVirtualSettingsMediaDevice(lpparam.classLoader, list);
                                if (mock != null) {
                                    list.add(mock);
                                    log("[SoundFlow] injected 虚拟车机 into LocalMediaManager.getMediaDevices");
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                log("[+] Hooked LocalMediaManager.getMediaDevices");
            }
        } catch (Throwable t) {
            log("[-] LocalMediaManager list hook: " + t.getMessage());
        }
    }

    private void hookCirculateWorldDevices(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            Class<?> manager = XposedHelpers.findClassIfExists("com.miui.circulate.api.service.o", lpparam.classLoader);
            Class<?> infoCls = XposedHelpers.findClassIfExists("com.miui.circulate.api.service.CirculateDeviceInfo", lpparam.classLoader);
            if (manager == null || infoCls == null) return;
            for (String methodName : new String[]{"i", "k", "l", "m"}) {
                try {
                    XposedBridge.hookAllMethods(manager, methodName, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            try {
                                Object result = param.getResult();
                                if (!(result instanceof java.util.Collection)) return;
                                java.util.Collection<Object> list = (java.util.Collection<Object>) result;
                                if (!list.isEmpty() && list.iterator().next().getClass() != infoCls) return;
                                boolean has = false;
                                for (Object o : list) {
                                    String name = String.valueOf(XposedHelpers.getObjectField(o, "devicesName"));
                                    if (name != null && name.contains("虚拟车机")) { has = true; break; }
                                }
                                if (!has) {
                                    Object sample = list.isEmpty() ? null : list.iterator().next();
                                    Object virtual = createCirculateVirtualDevice(lpparam.classLoader, infoCls, sample);
                                    if (virtual != null) {
                                        Object service = findCirculateService(virtual);
                                        try { XposedHelpers.callMethod(param.thisObject, "s", virtual, service); } catch (Throwable ignored) {}
                                        list.add(virtual);
                                        notifyCirculateListeners(param.thisObject, virtual);
                                        log("[SoundFlow] injected 虚拟车机 into Circulate." + methodName);
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
                } catch (Throwable ignored) {}
            }

            try {
                XposedBridge.hookAllMethods(android.view.View.class, "setOnClickListener", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        try {
                            Object view = param.thisObject;
                            Object dev = XposedHelpers.callMethod(view, "getMDeviceInfo");
                            String name = dev == null ? null : String.valueOf(XposedHelpers.getObjectField(dev, "devicesName"));
                            if (name == null || !name.contains("虚拟车机") || param.args == null || param.args.length == 0) return;
                            Object original = param.args[0];
                            if (!(original instanceof android.view.View.OnClickListener)) return;
                            final android.view.View.OnClickListener delegate = (android.view.View.OnClickListener) original;
                            param.args[0] = (android.view.View.OnClickListener) v -> {
                                try { saveAudioMode("web"); } catch (Throwable ignored) {}
                                delegate.onClick(v);
                            };
                            log("[SoundFlow] wrapped 虚拟车机 click -> Web Audio");
                        } catch (Throwable ignored) {}
                    }
                });
            } catch (Throwable ignored) {}
            log("[+] Hooked HyperOS Circulate device list");
        } catch (Throwable t) {
            log("[-] Circulate device hook: " + t.getMessage());
        }
    }

    private void notifyCirculateListeners(Object manager, Object deviceInfo) {
        try {
            Object listeners = XposedHelpers.getObjectField(manager, "e");
            if (listeners instanceof java.util.List) {
                for (Object listener : new ArrayList<Object>((java.util.List<Object>) listeners)) {
                    try { XposedHelpers.callMethod(listener, "a", deviceInfo); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
    }

    private Object findCirculateService(Object deviceInfo) {
        try {
            Class<?> serviceCls = XposedHelpers.findClass(
                    "com.miui.circulate.api.service.CirculateServiceInfo", deviceInfo.getClass().getClassLoader());
            // 65536 是 HyperOS Circulate 的 AudioServiceClient 音频服务协议类型。
            Object service = XposedHelpers.callStaticMethod(serviceCls, "build", 65536);
            if (service == null) return null;
            setDeclaredField(service, "deviceId", "56495254");
            setDeclaredField(service, "connectState", Integer.valueOf(0));
            try {
                Object oldSet = XposedHelpers.getObjectField(deviceInfo, "circulateServices");
                if (oldSet instanceof java.util.Set) {
                    ((java.util.Set<Object>) oldSet).clear();
                    ((java.util.Set<Object>) oldSet).add(service);
                } else {
                    java.util.Set<Object> newSet = new HashSet<>();
                    newSet.add(service);
                    XposedHelpers.setObjectField(deviceInfo, "circulateServices", newSet);
                }
            } catch (Throwable ignored) {}
            return service;
        } catch (Throwable t) {
            log("[-] create Circulate audio service: " + t.getMessage());
            return null;
        }
    }

    private Object createCirculateVirtualDevice(ClassLoader cl, Class<?> infoCls, Object sample) {
        try {
            Object info;
            if (sample != null) {
                android.os.Parcel parcel = android.os.Parcel.obtain();
                try {
                    parcel.writeParcelable((android.os.Parcelable) sample, 0);
                    parcel.setDataPosition(0);
                    info = parcel.readParcelable(cl);
                } finally {
                    parcel.recycle();
                }
            } else {
                info = infoCls.getConstructor().newInstance();
            }
            if (info == null) return null;
            setDeclaredField(info, "id", "56495254");
            setDeclaredField(info, "idHash", "56495254");
            setDeclaredField(info, "devicesName", "虚拟车机");
            setDeclaredField(info, "devicesType", "audio");
            setDeclaredField(info, "deviceCategory", "audio");
            setDeclaredField(info, "supportOpenMiPlayDetail", Boolean.TRUE);
            setDeclaredField(info, "isSupportAudioToPc", Boolean.TRUE);
            setDeclaredField(info, "devicePriority", Integer.valueOf(999));
            log("[SoundFlow] created HyperOS Circulate 虚拟车机");
            return info;
        } catch (Throwable t) {
            log("[-] create Circulate 虚拟车机: " + t.getMessage());
            return null;
        }
    }

    private void setDeclaredField(Object target, String name, Object value) {
        try {
            java.lang.reflect.Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Throwable ignored) {}
    }

    private void hookHyperOsDeviceManager(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            Class<?> localManager = XposedHelpers.findClassIfExists(
                    "com.miui.miplay.audio.miplaycast.LocalMiplayAudioManager", lpparam.classLoader);
            if (localManager != null) {
                for (String methodName : new String[]{"g", "h"}) {
                    try {
                        XposedBridge.hookAllMethods(localManager, methodName, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                try { injectHyperOsAudioList(lpparam.classLoader, param.getResult(), "Local." + methodName); }
                                catch (Throwable ignored) {}
                            }
                        });
                    } catch (Throwable ignored) {}
                }
                try {
                    XposedBridge.hookAllMethods(localManager, "d", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            try {
                                if (param.args != null && param.args.length > 0) {
                                    injectHyperOsAudioList(lpparam.classLoader, param.args[0], "callback");
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
                } catch (Throwable ignored) {}

                Class<?> audioCls = XposedHelpers.findClassIfExists("com.miui.miplay.audio.api.AudioDevice", lpparam.classLoader);
                if (audioCls != null) {
                    for (String methodName : new String[]{"m", "n", "o", "p"}) {
                        try {
                            XposedBridge.hookAllMethods(audioCls, methodName, new XC_MethodHook() {
                                @Override
                                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                    try {
                                        Object info = XposedHelpers.callMethod(param.thisObject, "h");
                                        String name = String.valueOf(XposedHelpers.callMethod(info, "getName"));
                                        if (name != null && name.contains("虚拟车机")) {
                                            sVirtualAudioSelected = true;
                                            saveAudioMode("web");
                                            log("[SoundFlow] HyperOS selected 虚拟车机 -> Web Audio (" + methodName + ")");
                                        }
                                    } catch (Throwable ignored) {}
                                }
                            });
                        } catch (Throwable ignored) {}
                    }
                }
                log("[+] Hooked HyperOS LocalMiplayAudioManager");
            }

            Class<?> manager = XposedHelpers.findClassIfExists("com.miui.miplay.audio.device.DeviceManager", lpparam.classLoader);
            if (manager == null) return;
            for (String methodName : new String[]{"g", "m"}) {
                try {
                    XposedBridge.hookAllMethods(manager, methodName, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            try {
                                injectHyperOsAudioList(lpparam.classLoader, param.getResult(), "DeviceManager." + methodName);
                            } catch (Throwable ignored) {}
                        }
                    });
                } catch (Throwable ignored) {}
            }
            log("[+] Hooked HyperOS MiPlay DeviceManager");
        } catch (Throwable t) {
            log("[-] HyperOS DeviceManager hook: " + t.getMessage());
        }
    }

    private void injectHyperOsAudioList(ClassLoader cl, Object result, String tag) {
        if (!(result instanceof java.util.List)) return;
        java.util.List<Object> list = (java.util.List<Object>) result;
        String kind = list.isEmpty() ? "audio" : list.get(0).getClass().getName();
        boolean supported = list.isEmpty() || kind.equals("com.miui.miplay.audio.api.AudioDevice")
                || kind.equals("com.miui.miplay.audio.device.DeviceRecord");
        if (!supported) return;
        boolean has = false;
        for (Object o : list) {
            try {
                Object info = XposedHelpers.callMethod(o, kind.endsWith("DeviceRecord") ? "m" : "h");
                String name = String.valueOf(XposedHelpers.callMethod(info, "getName"));
                if (name != null && name.contains("虚拟车机")) { has = true; break; }
            } catch (Throwable ignored) {}
        }
        if (!has) {
            Object virtual = kind.endsWith("DeviceRecord")
                    ? createHyperOsVirtualDeviceRecord(cl, list)
                    : createHyperOsVirtualAudioDevice(cl);
            if (virtual != null) {
                list.add(virtual);
                log("[SoundFlow] injected 虚拟车机 into " + tag + " [" + kind + "]");
            }
        }
    }

    private Object createHyperOsVirtualDeviceRecord(ClassLoader cl, java.util.List<Object> examples) {
        try {
            Class<?> recordCls = XposedHelpers.findClass("com.miui.miplay.audio.device.DeviceRecord", cl);
            Class<?> baseCls = XposedHelpers.findClass("com.miui.miplay.audio.device.a", cl);
            Class<?> callbackCls = XposedHelpers.findClass("com.miui.miplay.audio.device.DeviceRecord$b", cl);
            Object sampleBase = null;
            for (Object o : examples) {
                if (o != null && o.getClass() == recordCls) {
                    sampleBase = XposedHelpers.callMethod(o, "j");
                    if (sampleBase != null) break;
                }
            }
            if (sampleBase == null) return null;

            Object clonedBase = null;
            for (java.lang.reflect.Constructor<?> c : sampleBase.getClass().getDeclaredConstructors()) {
                if (c.getParameterCount() == 1 && c.getParameterTypes()[0] == baseCls) {
                    c.setAccessible(true);
                    clonedBase = c.newInstance(sampleBase);
                    break;
                }
            }
            if (clonedBase == null) return null;

            Object info = XposedHelpers.callMethod(clonedBase, "e");
            if (info != null) {
                try { XposedHelpers.callMethod(info, "setName", "虚拟车机"); } catch (Throwable ignored) {}
                try {
                    Bundle extra = (Bundle) XposedHelpers.callMethod(info, "getExtra");
                    if (extra == null) extra = new Bundle();
                    putReflectiveBoolean(extra, info.getClass(), "AUDIO_SUPPORT", true);
                    putReflectiveBoolean(extra, info.getClass(), "EXTRA_SUPPORT_ABSOLUTE_VOLUME", true);
                    putReflectiveBoolean(extra, info.getClass(), "EXTRA_KEY_IS_XIAOMI_CAR", true);
                    putReflectiveString(extra, info.getClass(), "EXTRA_KEY_DEVICE_MAC", VIRTUAL_MAC);
                    java.lang.reflect.Field mf = info.getClass().getDeclaredField("mExtra");
                    mf.setAccessible(true); mf.set(info, extra);
                } catch (Throwable ignored) {}
            }

            java.lang.reflect.InvocationHandler handler = (proxy, method, args) -> {
                try { saveAudioMode("web"); } catch (Throwable ignored) {}
                Class<?> rt = method.getReturnType();
                if (rt == int.class) return 0;
                if (rt == boolean.class) return false;
                return null;
            };
            Object callback = java.lang.reflect.Proxy.newProxyInstance(cl, new Class<?>[]{callbackCls}, handler);
            for (java.lang.reflect.Constructor<?> c : recordCls.getDeclaredConstructors()) {
                if (c.getParameterCount() == 2 && c.getParameterTypes()[0] == baseCls
                        && c.getParameterTypes()[1] == callbackCls) {
                    c.setAccessible(true);
                    Object rec = c.newInstance(clonedBase, callback);
                    log("[SoundFlow] created HyperOS DeviceRecord 虚拟车机");
                    return rec;
                }
            }
        } catch (Throwable t) {
            log("[-] create HyperOS DeviceRecord: " + t.getMessage());
        }
        return null;
    }

    private Object createHyperOsVirtualAudioDevice(ClassLoader cl) {
        try {
            Class<?> infoCls = XposedHelpers.findClass("com.miui.miplay.audio.data.DeviceInfo", cl);
            Class<?> tokenCls = XposedHelpers.findClass("com.miui.miplay.audio.AudioDeviceToken", cl);
            Class<?> audioCls = XposedHelpers.findClass("com.miui.miplay.audio.api.AudioDevice", cl);
            Class<?> ctrlCls = XposedHelpers.findClass("com.miui.miplay.audio.IAudioDeviceController", cl);

            Bundle extras = new Bundle();
            putReflectiveBoolean(extras, infoCls, "AUDIO_SUPPORT", true);
            putReflectiveBoolean(extras, infoCls, "EXTRA_SUPPORT_ABSOLUTE_VOLUME", true);
            putReflectiveBoolean(extras, infoCls, "EXTRA_KEY_IS_XIAOMI_CAR", true);
            putReflectiveString(extras, infoCls, "EXTRA_KEY_DEVICE_MAC", VIRTUAL_MAC);
            putReflectiveString(extras, infoCls, "EXTRA_KEY_BLUETOOTH_MAC", VIRTUAL_MAC);
            putReflectiveString(extras, infoCls, "EXTRA_KEY_MI_PLAY_DEVICE_TYPE", "2");

            Bitmap icon = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
            Object info = null;
            for (java.lang.reflect.Constructor<?> c : infoCls.getDeclaredConstructors()) {
                Class<?>[] pts = c.getParameterTypes();
                if (pts.length == 4 && pts[0] == String.class && pts[1] == Bitmap.class
                        && pts[2] == int.class && pts[3] == Bundle.class) {
                    c.setAccessible(true);
                    info = c.newInstance("虚拟车机", icon, 2, extras);
                    break;
                }
            }
            if (info == null) return null;

            final java.lang.reflect.InvocationHandler handler = (proxy, method, args) -> {
                String n = method.getName();
                if ("asBinder".equals(n)) return proxy;
                if ("transact".equals(n)) {
                    try { saveAudioMode("web"); } catch (Throwable ignored) {}
                    return true;
                }
                if ("queryLocalInterface".equals(n)) return proxy;
                if ("getInterfaceDescriptor".equals(n)) return "com.miui.miplay.audio.IAudioDeviceController";
                if ("isBinderAlive".equals(n) || "pingBinder".equals(n)) return true;
                if (n != null && (n.contains("select") || n.contains("connect") || n.contains("active")
                        || n.contains("takeOver") || n.contains("transfer") || n.contains("start"))) {
                    try { saveAudioMode("web"); } catch (Throwable ignored) {}
                }
                Class<?> rt = method.getReturnType();
                if (rt == boolean.class) return false;
                if (rt == int.class) return 0;
                if (rt == long.class) return 0L;
                if (rt == float.class) return 0f;
                if (rt == double.class) return 0d;
                if (rt == short.class) return (short) 0;
                if (rt == byte.class) return (byte) 0;
                if (rt == char.class) return (char) 0;
                return null;
            };
            Object ctrl = java.lang.reflect.Proxy.newProxyInstance(cl, new Class<?>[]{ctrlCls, android.os.IBinder.class}, handler);
            Object token = null;
            for (java.lang.reflect.Constructor<?> c : tokenCls.getDeclaredConstructors()) {
                Class<?>[] pts = c.getParameterTypes();
                if (pts.length == 4 && pts[0] == String.class && pts[1] == infoCls
                        && pts[2] == ctrlCls && pts[3] == int.class) {
                    c.setAccessible(true);
                    token = c.newInstance("VIRTUAL_CARWITH", info, ctrl, 0);
                    break;
                }
            }
            if (token == null) return null;
            for (java.lang.reflect.Constructor<?> c : audioCls.getDeclaredConstructors()) {
                if (c.getParameterCount() == 1 && c.getParameterTypes()[0] == tokenCls) {
                    c.setAccessible(true);
                    Object dev = c.newInstance(token);
                    log("[SoundFlow] created HyperOS MiPlay 虚拟车机");
                    return dev;
                }
            }
        } catch (Throwable t) {
            log("[-] create HyperOS virtual device: " + t.getMessage());
        }
        return null;
    }

    private void putReflectiveBoolean(Bundle b, Class<?> infoCls, String fieldName, boolean value) {
        try {
            String key = (String) infoCls.getField(fieldName).get(null);
            if (key != null) b.putBoolean(key, value);
        } catch (Throwable ignored) {}
    }

    private void putReflectiveString(Bundle b, Class<?> infoCls, String fieldName, String value) {
        try {
            String key = (String) infoCls.getField(fieldName).get(null);
            if (key != null) b.putString(key, value);
        } catch (Throwable ignored) {}
    }

    private Object createVirtualSettingsMediaDevice(ClassLoader cl, java.util.List<Object> examples) {
        java.util.List<Class<?>> types = new ArrayList<>();
        for (Object o : examples) {
            if (o != null) types.add(o.getClass());
        }
        String[] names = new String[] {
            "com.android.settingslib.media.BluetoothMediaDevice",
            "com.android.settingslib.media.MediaDevice"
        };
        for (String n : names) {
            try {
                Class<?> c = XposedHelpers.findClassIfExists(n, cl);
                if (c != null) types.add(c);
            } catch (Throwable ignored) {}
        }
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        BluetoothDevice mockBt = adapter != null ? adapter.getRemoteDevice(VIRTUAL_MAC) : null;
        Context ctx = sAppContext != null ? sAppContext : BridgeServer.sContext;
        for (Class<?> c : types) {
            for (java.lang.reflect.Constructor<?> ctor : c.getDeclaredConstructors()) {
                try {
                    ctor.setAccessible(true);
                    Class<?>[] pts = ctor.getParameterTypes();
                    Object[] args = new Object[pts.length];
                    boolean ok = true;
                    for (int i = 0; i < pts.length; i++) {
                        Class<?> t = pts[i];
                        if (Context.class.isAssignableFrom(t)) args[i] = ctx;
                        else if (BluetoothDevice.class.isAssignableFrom(t)) args[i] = mockBt;
                        else if (t == String.class) args[i] = "虚拟车机";
                        else if (t == boolean.class || t == Boolean.class) args[i] = Boolean.TRUE;
                        else if (t == int.class || t == Integer.class) args[i] = 2;
                        else if (t == long.class || t == Long.class) args[i] = 2L;
                        else { ok = false; break; }
                    }
                    if (ok && ctx != null && mockBt != null) {
                        Object dev = ctor.newInstance(args);
                        log("[SoundFlow] created virtual SettingsLib device via " + c.getName());
                        return dev;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private Object tryNewDeviceInfo(Class<?> di) {
        if (di == null) return null;
        Context ctx = sAppContext != null ? sAppContext : BridgeServer.sContext;
        for (java.lang.reflect.Constructor<?> c : di.getDeclaredConstructors()) {
            try {
                c.setAccessible(true);
                Class<?>[] pts = c.getParameterTypes();
                Object[] args = new Object[pts.length];
                boolean ok = true;
                for (int i = 0; i < pts.length; i++) {
                    Class<?> t = pts[i];
                    if (t == String.class) args[i] = (i == 0 ? "VIRTUAL_CARWITH" : "虚拟车机");
                    else if (Context.class.isAssignableFrom(t)) args[i] = ctx;
                    else if (t == boolean.class || t == Boolean.class) args[i] = Boolean.TRUE;
                    else if (t == int.class || t == Integer.class) args[i] = (i == 0 ? 2 : 1);
                    else if (t == long.class || t == Long.class) args[i] = 2L;
                    else { ok = false; break; }
                }
                if (ok) return c.newInstance(args);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    // =========================================================================
    // HyperOS 控制中心声音卡片（QSControlMiPlayDetailContent）专属流转入口
    // =========================================================================
    private static final AtomicBoolean sQsDetailHooked = new AtomicBoolean(false);
    private static volatile java.lang.ref.WeakReference<android.view.ViewGroup> sLastQsContentRef = null;

    private void hookHyperOsControlCenterSoundCard(final XC_LoadPackage.LoadPackageParam lpparam) {
        log("[SoundFlow] Installing HyperOS Control Center Sound Card hooks in: " + lpparam.packageName);

        // 0. 全局监听 View.onAttachedToWindow，捕获任何 QSControlMiPlayDetailContent
        try {
            XposedHelpers.findAndHookMethod(android.view.View.class, "onAttachedToWindow", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    try {
                        Object obj = param.thisObject;
                        if (obj == null) return;
                        String name = obj.getClass().getName();
                        if (name.contains("QSControlMiPlayDetailContent")) {
                            log("[SoundFlow] QSControlMiPlayDetailContent View attached: " + name);
                            if (obj instanceof android.view.ViewGroup) {
                                android.view.ViewGroup vg = (android.view.ViewGroup) obj;
                                injectVirtualCarPillToQsContent(vg);
                                ensureHeightExpanded(vg);
                            }
                            hookHyperOsQsDetailContent(obj.getClass());
                        }
                    } catch (Throwable ignored) {}
                }
            });
            log("[SoundFlow] Hooked View.onAttachedToWindow for QSControlMiPlayDetailContent");
        } catch (Throwable t) {
            log("[-] Error hooking View.onAttachedToWindow: " + t.getMessage());
        }

        // 1. 针对已知类名直接挂钩
        String[] candidateClasses = new String[] {
            "com.android.systemui.qs.miplay.QSControlMiPlayDetailContent",
            "com.android.systemui.QSControlMiPlayDetailContent",
            "com.miui.systemui.plugin.QSControlMiPlayDetailContent",
            "com.miui.circulate.world.miplay.QSControlMiPlayDetailContent"
        };
        for (String cn : candidateClasses) {
            try {
                Class<?> cls = XposedHelpers.findClassIfExists(cn, lpparam.classLoader);
                if (cls != null) {
                    hookHyperOsQsDetailContent(cls);
                }
            } catch (Throwable ignored) {}
        }
    }

    private static void ensureHeightExpanded(android.view.ViewGroup container) {
        if (container == null) return;
        try {
            android.view.ViewGroup.LayoutParams lp = container.getLayoutParams();
            if (lp != null && lp.height > 0) {
                float density = container.getContext().getResources().getDisplayMetrics().density;
                int extraH = (int) (74 * density + 0.5f);
                lp.height += extraH;
                container.setLayoutParams(lp);
                try {
                    XposedHelpers.setIntField(container, "mTargetHeight", lp.height);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private static void hookHyperOsQsDetailContent(final Class<?> qsContentCls) {
        if (qsContentCls == null) return;
        if (!sQsDetailHooked.compareAndSet(false, true)) {
            return;
        }
        log("[+] Hooking HyperOS QSControlMiPlayDetailContent: " + qsContentCls.getName());

        XC_MethodHook injectHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                try {
                    if (param.thisObject == null) return;
                    String clsName = param.thisObject.getClass().getName();
                    if (!clsName.contains("QSControlMiPlayDetailContent")) return;
                    if (!(param.thisObject instanceof android.view.ViewGroup)) return;
                    final android.view.ViewGroup thisObj = (android.view.ViewGroup) param.thisObject;
                    injectVirtualCarPillToQsContent(thisObj);
                } catch (Throwable t) {
                    log("[-] Error in QSControlMiPlayDetailContent hook callback: " + t.getMessage());
                }
            }
        };

        for (String mName : new String[]{"onFinishInflate", "onAttachedToWindow", "prepareShowPanel", "setDetailShowing", "refreshDeviceList"}) {
            try {
                for (java.lang.reflect.Method m : qsContentCls.getDeclaredMethods()) {
                    if (m.getName().equals(mName)) {
                        XposedBridge.hookMethod(m, injectHook);
                    }
                }
            } catch (Throwable ignored) {}
        }

        // 挂钩 updateHeight 动态扩充容器高度
        try {
            XposedBridge.hookAllMethods(qsContentCls, "updateHeight", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    try {
                        if (param.thisObject instanceof android.view.ViewGroup) {
                            android.view.ViewGroup container = (android.view.ViewGroup) param.thisObject;
                            injectVirtualCarPillToQsContent(container);
                            ensureHeightExpanded(container);
                        }
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}

        // 同步退出与划走关闭：防止划走时停滞 1 秒
        for (String hideMethod : new String[]{"setDetailShowing", "onDetachedFromWindow", "setVisibility"}) {
            try {
                for (java.lang.reflect.Method m : qsContentCls.getDeclaredMethods()) {
                    if (m.getName().equals(hideMethod)) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                try {
                                    if (param.thisObject instanceof android.view.ViewGroup) {
                                        android.view.ViewGroup vg = (android.view.ViewGroup) param.thisObject;
                                        android.view.View pill = vg.findViewWithTag("CARWITH_VIRTUAL_CAR_PILL");
                                        if (pill != null) {
                                            if ("setDetailShowing".equals(param.method.getName())) {
                                                if (param.args != null && param.args.length > 0 && Boolean.FALSE.equals(param.args[0])) {
                                                    pill.setVisibility(android.view.View.GONE);
                                                }
                                            } else if ("onDetachedFromWindow".equals(param.method.getName())) {
                                                pill.setVisibility(android.view.View.GONE);
                                            } else if ("setVisibility".equals(param.method.getName())) {
                                                if (param.args != null && param.args.length > 0) {
                                                    pill.setVisibility((Integer) param.args[0]);
                                                }
                                            }
                                        }
                                    }
                                } catch (Throwable ignored) {}
                            }
                        });
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private static void injectVirtualCarPillToQsContent(final android.view.ViewGroup container) {
        if (container == null) return;
        container.post(new Runnable() {
            @Override
            public void run() {
                try {
                    final Context ctx = container.getContext();
                    if (ctx == null) return;

                    boolean connected = isCarwithConnectedLive();
                    android.view.View existingPill = null;
                    for (int i = container.getChildCount() - 1; i >= 0; i--) {
                        android.view.View child = container.getChildAt(i);
                        if (child != null && "CARWITH_VIRTUAL_CAR_PILL".equals(child.getTag())) {
                            if (existingPill == null) {
                                existingPill = child;
                            } else {
                                container.removeViewAt(i);
                            }
                        }
                    }
                    if (!connected) {
                        if (existingPill != null) {
                            existingPill.setVisibility(android.view.View.GONE);
                        }
                        return;
                    }
                    if (existingPill != null) {
                        existingPill.setVisibility(android.view.View.VISIBLE);
                        updatePillState(existingPill, isWebAudioActive());
                        return;
                    }

                    // 寻找包含“本机”等设备的 RecyclerView
                    android.view.View recycler = null;
                    try {
                        recycler = (android.view.View) XposedHelpers.callMethod(container, "getMRecycler");
                    } catch (Throwable ignored) {}
                    if (recycler == null) {
                        for (int i = 0; i < container.getChildCount(); i++) {
                            android.view.View child = container.getChildAt(i);
                            if (child != null && child.getClass().getName().contains("RecyclerView")) {
                                recycler = child;
                                break;
                            }
                        }
                    }

                    final android.widget.LinearLayout vPill = new android.widget.LinearLayout(ctx);
                    vPill.setTag("CARWITH_VIRTUAL_CAR_PILL");
                    vPill.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                    vPill.setGravity(android.view.Gravity.CENTER_VERTICAL);
                    vPill.setClickable(true);

                    float density = ctx.getResources().getDisplayMetrics().density;
                    sLastQsContentRef = new java.lang.ref.WeakReference<>(container);
                    // 尺寸完全对齐系统原生选项：高度 48dp，圆角 16dp，左右边距 16dp，底部边距 16dp 与左右对称
                    int h = (int) (48 * density + 0.5f);
                    int marginH = (int) (16 * density + 0.5f);
                    int marginT = (int) (6 * density + 0.5f);
                    int marginB = (int) (16 * density + 0.5f); // 底部边距 16dp，与左右边框完全一致！
                    int padH = (int) (16 * density + 0.5f);

                    android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT, h);
                    lp.leftMargin = marginH;
                    lp.rightMargin = marginH;
                    lp.topMargin = marginT;
                    lp.bottomMargin = marginB;
                    vPill.setLayoutParams(lp);
                    vPill.setPadding(padH, 0, padH, 0);

                    // 1. 车辆标识图标
                    android.widget.TextView iv = new android.widget.TextView(ctx);
                    iv.setTag("pill_icon");
                    iv.setText("🚗");
                    iv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 18);
                    iv.setGravity(android.view.Gravity.CENTER);
                    android.widget.LinearLayout.LayoutParams iconLp = new android.widget.LinearLayout.LayoutParams(
                            (int) (28 * density + 0.5f), (int) (28 * density + 0.5f));
                    iconLp.rightMargin = (int) (10 * density + 0.5f);
                    vPill.addView(iv, iconLp);

                    // 2. 主标题
                    android.widget.TextView tv = new android.widget.TextView(ctx);
                    tv.setTag("pill_title");
                    tv.setText("虚拟车机 (网页输出)");
                    tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15);
                    tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                    android.widget.LinearLayout.LayoutParams titleLp = new android.widget.LinearLayout.LayoutParams(
                            0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
                    vPill.addView(tv, titleLp);

                    // 3. 状态标识 Badge
                    android.widget.TextView badge = new android.widget.TextView(ctx);
                    badge.setTag("pill_badge");
                    badge.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12);
                    badge.setGravity(android.view.Gravity.CENTER);
                    vPill.addView(badge, new android.widget.LinearLayout.LayoutParams(
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

                    // 4. 实时动画同步监听器：完美跟随系统退出动画，绝不停滞1秒
                    final android.view.View finalRecycler = recycler;
                    final android.view.ViewTreeObserver.OnPreDrawListener preDrawListener = new android.view.ViewTreeObserver.OnPreDrawListener() {
                        @Override
                        public boolean onPreDraw() {
                            if (!vPill.isAttachedToWindow()) return true;
                            if (!isCarwithConnectedLive()) {
                                vPill.setVisibility(android.view.View.GONE);
                                return true;
                            }
                            if (finalRecycler != null) {
                                vPill.setTranslationY(finalRecycler.getTranslationY());
                                vPill.setTranslationX(finalRecycler.getTranslationX());
                                vPill.setScaleX(finalRecycler.getScaleX());
                                vPill.setScaleY(finalRecycler.getScaleY());
                                float baseAlpha = isWebAudioActive() ? 1.0f : 0.75f;
                                vPill.setAlpha(finalRecycler.getAlpha() * baseAlpha);
                                if (finalRecycler.getVisibility() != android.view.View.VISIBLE) {
                                    vPill.setVisibility(finalRecycler.getVisibility());
                                }
                            }
                            return true;
                        }
                    };
                    vPill.getViewTreeObserver().addOnPreDrawListener(preDrawListener);

                    // 4.1 监听原生设备列表（“本机”等）点击：当用户切回本机时，立即同步取消虚拟车机选中态
                    if (recycler != null) {
                        try {
                            XposedHelpers.findAndHookMethod(recycler.getClass(), "dispatchTouchEvent", MotionEvent.class, new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                    MotionEvent ev = (MotionEvent) param.args[0];
                                    if (ev != null && ev.getAction() == MotionEvent.ACTION_UP) {
                                        if (sVirtualAudioSelected) {
                                            log("[SoundFlow] User clicked native device -> switching back to phone speaker");
                                            sVirtualAudioSelected = false;
                                            sCachedAudioMode = "system";
                                            sAudioModeCacheTime = SystemClock.elapsedRealtime();
                                            saveAudioMode("system");
                                            updatePillState(vPill, false);
                                            if (param.thisObject instanceof android.view.View) {
                                                ((android.view.View) param.thisObject).setAlpha(1.0f);
                                            }
                                        }
                                    }
                                }
                            });
                        } catch (Throwable ignored) {}
                    }

                    // 5. 点击交互：切换声音输出流转
                    vPill.setOnClickListener(new android.view.View.OnClickListener() {
                        @Override
                        public void onClick(android.view.View v) {
                            try {
                                boolean toWeb = !sVirtualAudioSelected;
                                applyAudioModeToggle(v.getContext(), toWeb);
                                updatePillState(vPill, toWeb);
                                if (finalRecycler != null) {
                                    finalRecycler.setAlpha(toWeb ? 0.55f : 1.0f);
                                }
                            } catch (Throwable t) {
                                log("[-] Error in virtual car pill onClick: " + t.getMessage());
                            }
                        }
                    });

                    // 插入到 RecyclerView 正下方
                    if (recycler != null) {
                        int idx = container.indexOfChild(recycler);
                        if (idx >= 0) {
                            container.addView(vPill, idx + 1);
                        } else {
                            container.addView(vPill);
                        }
                    } else {
                        container.addView(vPill);
                    }

                    updatePillState(vPill, isWebAudioActive());
                    log("[SoundFlow] Successfully injected '虚拟车机 (网页输出)' pill button into HyperOS Sound Card!");
                } catch (Throwable t) {
                    log("[-] Error in injectVirtualCarPillToQsContent: " + t.getMessage());
                }
            }
        });
    }

    private static void updatePillState(android.view.View vPill, boolean isWeb) {
        if (vPill == null) return;
        try {
            Context ctx = vPill.getContext();
            float density = ctx.getResources().getDisplayMetrics().density;
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();

            // 精准匹配系统选项圆角：16dp 圆角矩形（与系统“本机”卡片完全一致）
            float cornerRadius = 16 * density;
            bg.setCornerRadius(cornerRadius);

            android.widget.TextView tv = (android.widget.TextView) vPill.findViewWithTag("pill_title");
            android.widget.TextView badge = (android.widget.TextView) vPill.findViewWithTag("pill_badge");

            if (isWeb) {
                bg.setColor(0xFFFFFFFF); // 激活态：高亮纯白背景
                if (tv != null) tv.setTextColor(0xFF000000); // 纯黑粗体字
                if (badge != null) {
                    badge.setText("● 使用中");
                    badge.setTextColor(0xFF007AFF);
                }
                vPill.setAlpha(1.0f);
            } else {
                bg.setColor(0x28FFFFFF); // 未激活态：半透明磨砂质感背景
                if (tv != null) tv.setTextColor(0xFFFFFFFF); // 纯白字
                if (badge != null) {
                    badge.setText("点击切换");
                    badge.setTextColor(0x88FFFFFF);
                }
                vPill.setAlpha(0.75f);
            }
            vPill.setBackground(bg);
        } catch (Throwable ignored) {}
    }

    private static boolean isWebAudioActive() {
        return sVirtualAudioSelected || "web".equalsIgnoreCase(sCachedAudioMode) || "web".equalsIgnoreCase(getAudioMode());
    }

    private static void applyAudioModeToggle(Context ctx, boolean toWeb) {
        String newMode = toWeb ? "web" : "system";
        sVirtualAudioSelected = toWeb;
        sCachedAudioMode = newMode;
        sAudioModeCacheTime = SystemClock.elapsedRealtime();
        saveAudioMode(newMode);

        if (ctx != null) {
            try {
                android.provider.Settings.Global.putString(ctx.getContentResolver(), "tesla_audio_mode", newMode);
            } catch (Throwable ignored) {}

            Intent update = new Intent("com.tesla.carwith.UPDATE_CONFIG");
            update.putExtra("audio_mode", newMode);
            update.addFlags(0x01000000 | Intent.FLAG_RECEIVER_FOREGROUND);
            try { ctx.sendBroadcast(update); } catch (Throwable ignored) {}

            // 异步 HTTP 触达本地 BridgeServer 开启/停止音频推流
            new Thread(() -> {
                try {
                    java.net.URL u = new java.net.URL("http://127.0.0.1:8080/api/audio?mode=" + (toWeb ? "web" : "speaker"));
                    java.net.HttpURLConnection conn = (java.net.HttpURLConnection) u.openConnection();
                    conn.setConnectTimeout(800);
                    conn.setReadTimeout(800);
                    conn.getResponseCode();
                    conn.disconnect();
                } catch (Throwable ignored) {}
            }).start();

            try {
                android.widget.Toast.makeText(ctx,
                        toWeb ? "已切换声音输出至：虚拟车机 (网页输出)" : "已切换声音输出至：本机扬声器",
                        android.widget.Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {}
        }
        log("[SoundFlow] applyAudioModeToggle -> " + newMode);
    }

    private void hookSystemUiSoundFlow(XC_LoadPackage.LoadPackageParam lpparam) {
        log("[+] Installing clean SystemUI Sound Flow hooks for: " + lpparam.packageName);
        try {
            // 监听 CarWith 网页/APP 发出的音频模式与连接状态更新广播
            final BroadcastReceiver sysUiUpdateReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    if (intent.hasExtra("carwith_connected")) {
                        boolean c = intent.getBooleanExtra("carwith_connected", false);
                        sVirtualDisplayActive = c;
                        if (sLastQsContentRef != null) {
                            android.view.ViewGroup vg = sLastQsContentRef.get();
                            if (vg != null) {
                                android.view.View pill = vg.findViewWithTag("CARWITH_VIRTUAL_CAR_PILL");
                                if (pill != null) {
                                    vg.post(() -> pill.setVisibility(c ? android.view.View.VISIBLE : android.view.View.GONE));
                                }
                            }
                        }
                    }
                    String a = intent.getStringExtra("audio_mode");
                    if (a != null) {
                        sCachedAudioMode = a;
                        sAudioModeCacheTime = SystemClock.elapsedRealtime();
                        log("[SoundFlow SystemUI] Received audio_mode update: " + a);
                        boolean toWeb = ("web".equalsIgnoreCase(a) || "virtual".equalsIgnoreCase(a));
                        sVirtualAudioSelected = toWeb;
                        if (sLastQsContentRef != null) {
                            android.view.ViewGroup vg = sLastQsContentRef.get();
                            if (vg != null) {
                                android.view.View pill = vg.findViewWithTag("CARWITH_VIRTUAL_CAR_PILL");
                                if (pill != null) {
                                    vg.post(() -> updatePillState(pill, toWeb));
                                }
                            }
                        }
                    }
                };
            };

            try {
                Class<?> atClass = Class.forName("android.app.ActivityThread");
                Method currentAppMethod = atClass.getMethod("currentApplication");
                Application app = (Application) currentAppMethod.invoke(null);
                if (app != null) {
                    IntentFilter filter = new IntentFilter("com.tesla.carwith.UPDATE_CONFIG");
                    if (Build.VERSION.SDK_INT >= 33) {
                        app.registerReceiver(sysUiUpdateReceiver, filter, Context.RECEIVER_EXPORTED);
                    } else {
                        app.registerReceiver(sysUiUpdateReceiver, filter);
                    }
                    log("[+] Registered UPDATE_CONFIG receiver in SystemUI/Plugin.");
                }
            } catch (Throwable ignored) {}

            XposedHelpers.findAndHookMethod(android.app.Application.class, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    try {
                        android.app.Application app = (android.app.Application) param.thisObject;
                        if (app != null) {
                            IntentFilter filter = new IntentFilter("com.tesla.carwith.UPDATE_CONFIG");
                            if (Build.VERSION.SDK_INT >= 33) {
                                app.registerReceiver(sysUiUpdateReceiver, filter, Context.RECEIVER_EXPORTED);
                            } else {
                                app.registerReceiver(sysUiUpdateReceiver, filter);
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            });

            // Android 新版不允许 BluetoothAdapter.setActiveDevice(null)；统一吞掉，避免 SystemUI 崩溃。
            try {
                XposedBridge.hookAllMethods(BluetoothAdapter.class, "setActiveDevice", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        if (param.args != null && param.args.length > 0 && param.args[0] == null) {
                            Class<?> rt = ((java.lang.reflect.Method) param.method).getReturnType();
                            param.setResult(rt == boolean.class ? Boolean.FALSE : null);
                        }
                    }
                });
            } catch (Throwable ignored) {}

            log("[+] Clean SystemUI Sound Flow hooks successfully installed.");
        } catch (Throwable t) {
            log("[-] Error installing SystemUI Sound Flow hooks: " + t.getMessage());
        }
    }

    // =========================================================================
    // 7. AudioTrack PCM 实时捕获与低延迟流转
    // =========================================================================
    private static final java.util.concurrent.atomic.AtomicLong sPcmUdpSeq = new java.util.concurrent.atomic.AtomicLong();
    private static volatile java.net.DatagramSocket sPcmUdpSocket = null;
    private static final java.net.InetAddress sLoopbackAddr = java.net.InetAddress.getLoopbackAddress();

    /** 将 PCM 通过 UDP 8089 送入 BridgeServer（跨进程）；同进程则直接入队 */
    private static void sendPcm(byte[] pcm) {
        if (pcm == null || pcm.length == 0) return;
        // 同进程（com.miui.carlink 宿主）直接入队；其它进程走 UDP
        boolean local = false;
        try {
            if (com.tesla.carwith.BridgeServer.isRunning()) {
                com.tesla.carwith.BridgeServer.feedPcmDataFromTrack(pcm);
                local = true;
            }
        } catch (Throwable ignored) {}
        if (local) return;
        try {
            if (sPcmUdpSocket == null || sPcmUdpSocket.isClosed()) {
                sPcmUdpSocket = new java.net.DatagramSocket();
            }
            java.net.DatagramPacket pkt = new java.net.DatagramPacket(
                    pcm, pcm.length, sLoopbackAddr, 8089);
            sPcmUdpSocket.send(pkt);
        } catch (Throwable ignored) {}
    }

    private void hookAudioTrackCapture(XC_LoadPackage.LoadPackageParam lpparam) {
        log("[+] Installing AudioTrack PCM capture hooks for: " + lpparam.packageName);
        try {
            // 在媒体应用进程注册 UPDATE_CONFIG 广播监听器，实现免重启瞬间切换
            try {
                Class<?> atClass = Class.forName("android.app.ActivityThread");
                Method currentAppMethod = atClass.getMethod("currentApplication");
                Application app = (Application) currentAppMethod.invoke(null);
                if (app != null) {
                    sAppContext = app.getApplicationContext();
                    IntentFilter filter = new IntentFilter("com.tesla.carwith.UPDATE_CONFIG");
                    BroadcastReceiver r = new BroadcastReceiver() {
                        @Override
                        public void onReceive(Context context, Intent intent) {
                            if (intent == null) return;
                            String a = intent.getStringExtra("audio_mode");
                            if (a != null) {
                                sCachedAudioMode = a;
                                sAudioModeCacheTime = SystemClock.elapsedRealtime();
                                sVirtualAudioSelected = ("web".equalsIgnoreCase(a) || "virtual".equalsIgnoreCase(a));
                            }
                        }
                    };
                    if (Build.VERSION.SDK_INT >= 33) {
                        app.registerReceiver(r, filter, Context.RECEIVER_EXPORTED);
                    } else {
                        app.registerReceiver(r, filter);
                    }
                }
            } catch (Throwable ignored) {}
            try {
                XposedHelpers.findAndHookMethod(android.app.Application.class, "onCreate", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        try {
                            android.app.Application app = (android.app.Application) param.thisObject;
                            if (app != null) {
                                sAppContext = app.getApplicationContext();
                                IntentFilter filter = new IntentFilter("com.tesla.carwith.UPDATE_CONFIG");
                                BroadcastReceiver r = new BroadcastReceiver() {
                                    @Override
                                    public void onReceive(Context context, Intent intent) {
                                        if (intent == null) return;
                                        String a = intent.getStringExtra("audio_mode");
                                        if (a != null) {
                                            sCachedAudioMode = a;
                                            sAudioModeCacheTime = SystemClock.elapsedRealtime();
                                            sVirtualAudioSelected = ("web".equalsIgnoreCase(a) || "virtual".equalsIgnoreCase(a));
                                        }
                                    }
                                };
                                if (Build.VERSION.SDK_INT >= 33) {
                                    app.registerReceiver(r, filter, Context.RECEIVER_EXPORTED);
                                } else {
                                    app.registerReceiver(r, filter);
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                });
            } catch (Throwable ignored) {}
            XC_MethodHook audioWriteHook = new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        if (param.args == null || param.args.length == 0) return;
                        boolean webMode = sVirtualAudioSelected || "web".equalsIgnoreCase(sCachedAudioMode);
                        // 仅当网页端正在收流时才就地消音；PCM 经 UDP 送入宿主 BridgeServer
                        if (webMode) {
                            boolean doMute = true; // 既已选择虚拟车机，立即消音手机扬声器，严禁泄漏声音到手机
                            if (param.args[0] instanceof byte[]) {
                                byte[] data = (byte[]) param.args[0];
                                int offset = (param.args.length >= 2 && param.args[1] instanceof Integer) ? (Integer) param.args[1] : 0;
                                int size = (param.args.length >= 3 && param.args[2] instanceof Integer) ? (Integer) param.args[2] : data.length;
                                if (size > 0 && offset + size <= data.length) {
                                    byte[] pcm = new byte[size];
                                    System.arraycopy(data, offset, pcm, 0, size);
                                    sendPcm(pcm);
                                    if (doMute) java.util.Arrays.fill(data, offset, offset + size, (byte) 0);
                                }
                            } else if (param.args[0] instanceof short[]) {
                                short[] sdata = (short[]) param.args[0];
                                int offset = (param.args.length >= 2 && param.args[1] instanceof Integer) ? (Integer) param.args[1] : 0;
                                int size = (param.args.length >= 3 && param.args[2] instanceof Integer) ? (Integer) param.args[2] : sdata.length;
                                if (size > 0 && offset + size <= sdata.length) {
                                    byte[] pcm = new byte[size * 2];
                                    for (int i = 0; i < size; i++) {
                                        short s = sdata[offset + i];
                                        pcm[i * 2] = (byte) (s & 0xFF);
                                        pcm[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
                                    }
                                    sendPcm(pcm);
                                    if (doMute) java.util.Arrays.fill(sdata, offset, offset + size, (short) 0);
                                }
                            } else if (param.args[0] instanceof ByteBuffer) {
                                ByteBuffer bb = (ByteBuffer) param.args[0];
                                int size = (param.args.length >= 2 && param.args[1] instanceof Integer) ? (Integer) param.args[1] : bb.remaining();
                                if (size > 0) {
                                    ByteBuffer duplicate = bb.duplicate();
                                    byte[] pcm = new byte[size];
                                    duplicate.get(pcm, 0, Math.min(size, duplicate.remaining()));
                                    sendPcm(pcm);
                                    if (doMute) {
                                        int pos = bb.position();
                                        int limit = bb.limit();
                                        byte[] zeros = new byte[Math.min(size, bb.remaining())];
                                        bb.put(zeros);
                                        bb.position(pos);
                                        bb.limit(limit);
                                    }
                                }
                            }
                        }
                    }
            };
            // 只 Hook 最底层重载，避免便捷 write(...) 内部委托导致同一块 PCM 被采集两次。
            XposedHelpers.findAndHookMethod(android.media.AudioTrack.class, "write",
                    byte[].class, int.class, int.class, int.class, audioWriteHook);
            XposedHelpers.findAndHookMethod(android.media.AudioTrack.class, "write",
                    short[].class, int.class, int.class, int.class, audioWriteHook);
            XposedHelpers.findAndHookMethod(android.media.AudioTrack.class, "write",
                    ByteBuffer.class, int.class, audioWriteHook);
            log("[+] Hooked AudioTrack.write successfully.");
        } catch (Throwable t) {
            log("[-] Error hooking AudioTrack.write: " + t.getMessage());
        }
    }

    // =========================================================================
    // 8. Hook 车机端 CarWith 设置界面，动态注入“音频输出”选项
    // =========================================================================
    private void hookInCarSettings(ClassLoader classLoader) {
        log("[+] Installing In-Car Settings UI injection hooks...");
        try {
            Class<?> k1Class = XposedHelpers.findClassIfExists("com.carwith.common.utils.k1", classLoader);
            if (k1Class != null) {
                // A. 移除 prefer_auto_bt_play 黑名单
                XposedBridge.hookAllMethods(
                    k1Class,
                    "d",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            if (param.args != null && param.args.length > 0 && param.args[0] instanceof List) {
                                @SuppressWarnings("unchecked")
                                List<String> list = (List<String>) param.args[0];
                                list.remove("prefer_auto_bt_play");
                                log("[InCarSettings] Removed prefer_auto_bt_play from blacklist in k1.d");
                            }
                        }
                    }
                );

                // B. 注入或更新“音频输出”设置项
                XposedBridge.hookAllMethods(
                    k1Class,
                    "l",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            try {
                                List<?> categories = (List<?>) param.getResult();
                                if (categories == null) return;
                                injectAudioOutputSetting(classLoader, categories);
                                injectResolutionSetting(classLoader, categories);
                            } catch (Throwable t) {
                                log("[-] Error in k1.l injectAudioOutputSetting: " + t.getMessage());
                            }
                        }
                    }
                );
                log("[+] Hooked com.carwith.common.utils.k1 (d & l) for in-car settings.");
            }

            // C. 拦截 SettingsIndexAdapter.v0 (车机蓝牙与网页音频单选按钮点击)
            Class<?> adapterCls = XposedHelpers.findClassIfExists("com.carwith.launcher.settings.car.adapter.SettingsIndexAdapter", classLoader);
            if (adapterCls != null) {
                XposedBridge.hookAllMethods(
                    adapterCls,
                    "v0",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            if (param.args != null && param.args.length >= 2) {
                                boolean preferBt = (Boolean) param.args[0];
                                Object holder = param.args[1];
                                String mode = preferBt ? "bluetooth" : "web";
                                log("[InCarSettings] SettingsIndexAdapter.v0 intercepted: preferBt=" + preferBt + " -> audio_mode=" + mode);
                                saveAudioMode(mode);

                                try {
                                    Field spField = param.thisObject.getClass().getDeclaredField("g");
                                    spField.setAccessible(true);
                                    android.content.SharedPreferences sp = (android.content.SharedPreferences) spField.get(param.thisObject);
                                    if (sp != null) {
                                        sp.edit()
                                          .putBoolean("prefer_auto_bt_play_carlife", preferBt)
                                          .putBoolean("prefer_auto_bt_play", preferBt)
                                          .putBoolean("prefer_auto_bt_play_econnect", preferBt)
                                          .apply();
                                    }
                                } catch (Throwable t) {
                                    log("[-] Error updating SP in v0: " + t.getMessage());
                                }

                                if (holder != null) {
                                    try {
                                        Field fField = holder.getClass().getDeclaredField("f");
                                        Field gField = holder.getClass().getDeclaredField("g");
                                        fField.setAccessible(true);
                                        gField.setAccessible(true);
                                        Object fView = fField.get(holder);
                                        Object gView = gField.get(holder);
                                        if (fView != null) {
                                            Method aMethod = fView.getClass().getMethod("a", boolean.class);
                                            aMethod.invoke(fView, !preferBt);
                                        }
                                        if (gView != null) {
                                            Method aMethod = gView.getClass().getMethod("a", boolean.class);
                                            aMethod.invoke(gView, preferBt);
                                        }
                                    } catch (Throwable t) {
                                        log("[-] Error updating holder in v0: " + t.getMessage());
                                    }
                                }
                                // 绕过原版 Carlife 权限检查弹窗与限制
                                param.setResult(null);
                            }
                        }
                    }
                );
                log("[+] Hooked SettingsIndexAdapter.v0 successfully!");
            }

            // D. 拦截 SharedPreferencesImpl.getBoolean 同步显示状态
            Class<?> spImplClass = XposedHelpers.findClassIfExists("android.app.SharedPreferencesImpl", classLoader);
            if (spImplClass == null) {
                spImplClass = XposedHelpers.findClassIfExists("android.app.SharedPreferencesImpl", ClassLoader.getSystemClassLoader());
            }
            if (spImplClass != null) {
                XposedBridge.hookAllMethods(
                    spImplClass,
                    "getBoolean",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            if (param.args != null && param.args.length >= 1) {
                                String key = (String) param.args[0];
                                if ("prefer_auto_bt_play".equals(key) || "prefer_auto_bt_play_carlife".equals(key) || "prefer_auto_bt_play_econnect".equals(key)) {
                                    String mode = getAudioMode();
                                    boolean isBt = "bluetooth".equalsIgnoreCase(mode) || "native".equalsIgnoreCase(mode);
                                    param.setResult(isBt);
                                }
                            }
                        }
                    }
                );
            }

            // E. 拦截 SharedPreferences.Editor 写入事件
            Class<?> editorClass = XposedHelpers.findClassIfExists("android.app.SharedPreferencesImpl$EditorImpl", classLoader);
            if (editorClass == null) {
                editorClass = XposedHelpers.findClassIfExists("android.app.SharedPreferencesImpl$EditorImpl", ClassLoader.getSystemClassLoader());
            }
            if (editorClass != null) {
                // 车机分辨率：CarWith 设置里选择后立即写入并重建投屏表面
                try {
                    XposedBridge.hookAllMethods(
                        editorClass,
                        "putString",
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                if (param.args != null && param.args.length >= 2) {
                                    String key = (String) param.args[0];
                                    Object val = param.args[1];
                                    if ("tesla_resolution".equals(key) && val instanceof String) {
                                        String res = ((String) val).trim();
                                        log("[InCarSettings] Resolution setting saved: " + res);
                                        com.tesla.carwith.BridgeServer.saveConfig("resolution", res);
                                        onResolutionChanged(res);
                                    }
                                }
                            }
                        }
                    );
                } catch (Throwable t) {
                    log("[-] putString resolution hook failed: " + t.getMessage());
                }
                XposedBridge.hookAllMethods(
                    editorClass,
                    "putBoolean",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            if (param.args != null && param.args.length >= 2) {
                                String key = (String) param.args[0];
                                if ("prefer_auto_bt_play".equals(key) || "prefer_auto_bt_play_carlife".equals(key) || "prefer_auto_bt_play_econnect".equals(key)) {
                                    boolean preferBt = (Boolean) param.args[1];
                                    String mode = preferBt ? "bluetooth" : "web";
                                    log("[InCarSettings] Editor.putBoolean(" + key + ", " + preferBt + ") -> mode=" + mode);
                                    saveAudioMode(mode);
                                }
                            }
                        }
                    }
                );

                XposedBridge.hookAllMethods(
                    editorClass,
                    "putInt",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            if (param.args != null && param.args.length >= 2 && "prefer_auto_bt_play".equals(param.args[0])) {
                                int idx = (Integer) param.args[1];
                                String mode = (idx == 1) ? "web" : (idx == 2 ? "speaker" : "bluetooth");
                                log("[InCarSettings] Editor.putInt(prefer_auto_bt_play, " + idx + ") -> mode=" + mode);
                                saveAudioMode(mode);
                            }
                        }
                    }
                );

                XposedBridge.hookAllMethods(
                    editorClass,
                    "putString",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            if (param.args != null && param.args.length >= 2) {
                                String key = (String) param.args[0];
                                if ("prefer_auto_bt_play".equals(key) || "audio_mode".equals(key)) {
                                    String val = (String) param.args[1];
                                    if (val != null) {
                                        String mode = "bluetooth";
                                        if (val.contains("网页") || "web".equalsIgnoreCase(val) || val.contains("CarWith") || "virtual".equalsIgnoreCase(val)) {
                                            mode = "web";
                                        } else if (val.contains("扬声器") || "speaker".equalsIgnoreCase(val)) {
                                            mode = "speaker";
                                        }
                                        log("[InCarSettings] Editor.putString(" + key + ", " + val + ") -> mode=" + mode);
                                        saveAudioMode(mode);
                                    }
                                }
                            }
                        }
                    }
                );
            }
        } catch (Throwable t) {
            log("[-] Error in hookInCarSettings: " + t.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    /** 在 CarWith 车机设置里注入「车机分辨率」选项（虚拟车机内配置） */
    private static void injectResolutionSetting(ClassLoader classLoader, List<?> categories) {
        try {
            Class<?> scCls = XposedHelpers.findClassIfExists("com.carwith.common.bean.SettingCategory", classLoader);
            if (scCls == null) {
                log("[InCarSettings] SettingCategory class not found");
                return;
            }
            Object targetCat = null;
            for (Object cat : categories) {
                if (cat == null) continue;
                String router = null, title = null;
                try { router = (String) XposedHelpers.getObjectField(cat, "router"); } catch (Throwable ignored) {}
                try { title = (String) XposedHelpers.getObjectField(cat, "title"); } catch (Throwable ignored) {}
                log("[InCarSettings] category router=" + router + " title=" + title);
                if (targetCat == null && ("Audio".equalsIgnoreCase(router) || "Display".equalsIgnoreCase(router)
                        || (title != null && (title.contains("音频") || title.contains("显示") || title.contains("屏幕"))))) {
                    targetCat = cat;
                }
            }
            if (targetCat == null && !categories.isEmpty()) {
                targetCat = categories.get(0);
            }
            if (targetCat == null) return;

            List<Object> items = null;
            try { items = (List<Object>) XposedHelpers.getObjectField(targetCat, "value"); } catch (Throwable ignored) {}
            if (items == null) {
                items = new ArrayList<>();
                try { XposedHelpers.setObjectField(targetCat, "value", items); } catch (Throwable ignored) {}
            }
            for (Object itm : items) {
                if (itm == null) continue;
                try {
                    String k = (String) XposedHelpers.getObjectField(itm, "key");
                    if ("tesla_resolution".equals(k)) {
                        log("[InCarSettings] resolution item already present");
                        return;
                    }
                } catch (Throwable ignored) {}
            }

            String cur = com.tesla.carwith.BridgeServer.getResolution();
            int idx = 0;
            if ("1260x931".equals(cur)) idx = 1;
            else if ("1920x1080".equals(cur)) idx = 2;
            else if ("1280x720".equals(cur)) idx = 3;

            Object radio = scCls.newInstance();
            XposedHelpers.setObjectField(radio, "type", "radio");
            XposedHelpers.setObjectField(radio, "title", "车机分辨率");
            XposedHelpers.setObjectField(radio, "key", "tesla_resolution");
            XposedHelpers.setIntField(radio, "spValue", idx);
            List<Object> opts = new ArrayList<>();
            String[] titles = new String[] {"1920x1200 全屏", "1260x931 行驶", "1920x1080", "1280x720"};
            for (int i = 0; i < titles.length; i++) {
                Object o = scCls.newInstance();
                XposedHelpers.setObjectField(o, "type", "radioButton");
                XposedHelpers.setObjectField(o, "title", titles[i]);
                XposedHelpers.setObjectField(o, "key", "tesla_resolution");
                opts.add(o);
            }
            XposedHelpers.setObjectField(radio, "value", opts);
            items.add(radio);
            log("[InCarSettings] Injected 车机分辨率 into category, current=" + cur + " items=" + items.size());
        } catch (Throwable t) {
            log("[-] injectResolutionSetting failed: " + t.getMessage());
        }
    }

    private static void injectAudioOutputSetting(ClassLoader classLoader, List<?> categories) {
        try {
            Class<?> scCls = XposedHelpers.findClassIfExists("com.carwith.common.bean.SettingCategory", classLoader);
            if (scCls == null) return;

            Object audioCat = null;
            for (Object cat : categories) {
                if (cat == null) continue;
                String router = (String) XposedHelpers.getObjectField(cat, "router");
                String title = (String) XposedHelpers.getObjectField(cat, "title");
                if ("Audio".equalsIgnoreCase(router) || (title != null && title.contains("音频"))) {
                    audioCat = cat;
                    break;
                }
            }
            if (audioCat == null) return;

            List<Object> items = (List<Object>) XposedHelpers.getObjectField(audioCat, "value");
            if (items == null) {
                items = new ArrayList<>();
                XposedHelpers.setObjectField(audioCat, "value", items);
            }

            Object radioItem = null;
            for (Object itm : items) {
                if (itm == null) continue;
                String k = (String) XposedHelpers.getObjectField(itm, "key");
                if ("prefer_auto_bt_play".equals(k)) {
                    radioItem = itm;
                    break;
                }
            }

            String curMode = getAudioMode();
            int targetIndex = 0;
            if ("web".equals(curMode) || "virtual".equals(curMode)) {
                targetIndex = 1;
            } else if ("speaker".equals(curMode)) {
                targetIndex = 2;
            } else {
                targetIndex = 0; // bluetooth
            }

            if (radioItem == null) {
                radioItem = scCls.newInstance();
                XposedHelpers.setObjectField(radioItem, "type", "radio");
                XposedHelpers.setObjectField(radioItem, "title", "音频输出");
                XposedHelpers.setObjectField(radioItem, "key", "prefer_auto_bt_play");
                XposedHelpers.setIntField(radioItem, "spValue", targetIndex);

                List<Object> subItems = new ArrayList<>();
                Object opt0 = scCls.newInstance();
                XposedHelpers.setObjectField(opt0, "type", "radioButton");
                XposedHelpers.setObjectField(opt0, "title", "车机蓝牙");
                XposedHelpers.setObjectField(opt0, "key", "prefer_auto_bt_play");
                subItems.add(opt0);

                Object opt1 = scCls.newInstance();
                XposedHelpers.setObjectField(opt1, "type", "radioButton");
                XposedHelpers.setObjectField(opt1, "title", "CarWith 网页音频");
                XposedHelpers.setObjectField(opt1, "key", "prefer_auto_bt_play");
                subItems.add(opt1);

                Object opt2 = scCls.newInstance();
                XposedHelpers.setObjectField(opt2, "type", "radioButton");
                XposedHelpers.setObjectField(opt2, "title", "手机扬声器");
                XposedHelpers.setObjectField(opt2, "key", "prefer_auto_bt_play");
                subItems.add(opt2);

                XposedHelpers.setObjectField(radioItem, "value", subItems);
                items.add(radioItem);
                log("[InCarSettings] Injected new '音频输出' item with 3 radio options.");
            } else {
                XposedHelpers.setIntField(radioItem, "spValue", targetIndex);
                List<Object> subItems = (List<Object>) XposedHelpers.getObjectField(radioItem, "value");
                if (subItems == null || subItems.size() < 2) {
                    subItems = new ArrayList<>();
                    Object opt0 = scCls.newInstance();
                    XposedHelpers.setObjectField(opt0, "type", "radioButton");
                    XposedHelpers.setObjectField(opt0, "title", "车机蓝牙");
                    XposedHelpers.setObjectField(opt0, "key", "prefer_auto_bt_play");
                    subItems.add(opt0);

                    Object opt1 = scCls.newInstance();
                    XposedHelpers.setObjectField(opt1, "type", "radioButton");
                    XposedHelpers.setObjectField(opt1, "title", "CarWith 网页音频");
                    XposedHelpers.setObjectField(opt1, "key", "prefer_auto_bt_play");
                    subItems.add(opt1);

                    Object opt2 = scCls.newInstance();
                    XposedHelpers.setObjectField(opt2, "type", "radioButton");
                    XposedHelpers.setObjectField(opt2, "title", "手机扬声器");
                    XposedHelpers.setObjectField(opt2, "key", "prefer_auto_bt_play");
                    subItems.add(opt2);

                    XposedHelpers.setObjectField(radioItem, "value", subItems);
                } else if (subItems.size() == 2) {
                    XposedHelpers.setObjectField(subItems.get(1), "title", "CarWith 网页音频");
                    Object opt2 = scCls.newInstance();
                    XposedHelpers.setObjectField(opt2, "type", "radioButton");
                    XposedHelpers.setObjectField(opt2, "title", "手机扬声器");
                    XposedHelpers.setObjectField(opt2, "key", "prefer_auto_bt_play");
                    subItems.add(opt2);
                }
                log("[InCarSettings] Synchronized existing '音频输出' item: spValue=" + targetIndex);
            }
        } catch (Throwable t) {
            log("[-] Error in injectAudioOutputSetting: " + t.getMessage());
        }
    }
}
