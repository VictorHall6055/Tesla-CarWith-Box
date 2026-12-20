package com.tesla.carwith.virtualizer;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.hardware.usb.UsbAccessory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import com.tesla.carwith.BridgeServer;

import java.io.InputStream;
import java.util.Set;

/**
 * Tesla CarWith Box v5.3.11.2 控制中枢
 * 采用原生小米澎湃OS 4 (HyperOS 4) 液态玻璃视觉，通过硬件加速 WebView 呈现。
 * 完全脱离 KSU 模块依赖，内置后台常驻串流服务与 LSPosed 虚拟 AOA 握手总线。
 */
public class MainActivity extends Activity {
    private WebView mWebView;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 1. 设置沉浸式全面屏与自适应深浅色底色（防止初次加载闪白）
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
        boolean isNight = (getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        int initialBg = isNight ? Color.parseColor("#0c0d12") : Color.parseColor("#f4f5f8");
        w.setStatusBarColor(initialBg);
        w.setNavigationBarColor(initialBg);
        if (!isNight) {
            View decor = w.getDecorView();
            int flags = decor.getSystemUiVisibility() | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            decor.setSystemUiVisibility(flags);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            w.setDecorFitsSystemWindows(false);
        }

        // 2. 自动释放 WebUI 资产到公共临时目录供各进程共享
        try {
            java.io.File wrDir = new java.io.File("/data/local/tmp/webroot");
            wrDir.mkdirs();
            wrDir.setReadable(true, false);
            wrDir.setWritable(true, false);
            extractAssetToTmp("webroot/index.html", new java.io.File(wrDir, "index.html"));
            extractAssetToTmp("webroot/tesla.html", new java.io.File(wrDir, "tesla.html"));
            extractAssetToTmp("webroot/sponsor_qr.png", new java.io.File(wrDir, "sponsor_qr.png"));
        } catch (Throwable ignored) {}

        // 3. 自动启动后台虚拟车机串流服务
        try {
            startService(new Intent(this, TeslaBridgeService.class));
        } catch (Throwable t) {
            BridgeServer.start(this, 8080);
        }

        // 自动获取 Wi-Fi 组播锁 (支持局域网 LLMNR / mDNS 免手动配置解析 t.carwith.com)
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                android.net.wifi.WifiManager.MulticastLock lock = wm.createMulticastLock("CarWithMulticast");
                lock.setReferenceCounted(true);
                lock.acquire();
            }
        } catch (Throwable ignored) {}

        // 统一在主应用内申请 Root 授权并配置 80 -> 8080 与 53 -> 5354 重定向
        com.tesla.carwith.RootController.applyFirewallRulesAsync(this);
        BridgeServer.startHotspotWatchdog(this);

        // 4. 动态申请必要权限 (Android 12+ 蓝牙扫描与连接、Android 13+ 通知)
        checkAndRequestPermissions();

        // 5. 初始化全屏硬件加速 WebView
        mWebView = new WebView(this);
        mWebView.setBackgroundColor(initialBg);
        mWebView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        mWebView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        setContentView(mWebView);

        setupWebView();

        // 监听控制中心声音卡片广播，双向同步 App 界面
        try {
            IntentFilter filter = new IntentFilter("com.tesla.carwith.UPDATE_CONFIG");
            registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    String a = intent.getStringExtra("audio_mode");
                    if (a != null && mWebView != null) {
                        mWebView.post(() -> mWebView.evaluateJavascript(
                            "if (typeof chooseAudioMode === 'function') { " +
                            "  document.querySelectorAll('#view-audio .option-card').forEach(function(c){ c.classList.remove('selected'); });" +
                            "  var card = document.getElementById('card-audio-" + a + "');" +
                            "  if (card) card.classList.add('selected');" +
                            "  var lbl = document.getElementById('label-audio');" +
                            "  if (lbl) { var l = '" + a + "'; if (l==='web') l='CarWith 网页音频'; else if (l==='bluetooth') l='车载蓝牙直连'; else if (l==='speaker') l='手机本机扬声器'; else if (l==='system') l='虚拟车机 / 蓝牙 / 本机自由流转'; lbl.innerText = l; }" +
                            "}", null));
                    }
                }
            }, filter);
        } catch (Throwable ignored) {}
    }

    private void setupWebView() {
        WebSettings s = mWebView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setTextZoom(100);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);

        mWebView.addJavascriptInterface(new WebAppInterface(), "appBridge");

        mWebView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri != null && uri.getPath() != null && uri.getPath().startsWith("/tesla")) {
                    Intent it = new Intent(Intent.ACTION_VIEW, uri);
                    startActivity(it);
                    return true;
                }
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                // 页面加载完成后自动触发一次蓝牙设备枚举
                view.evaluateJavascript("if (typeof refreshBtDevices === 'function') refreshBtDevices();", null);
            }
        });

        mWebView.setWebChromeClient(new WebChromeClient());

        // 加载打包在 assets 中的澎湃 OS 4 WebUI
        mWebView.loadUrl("file:///android_asset/webroot/index.html");
    }

    private void checkAndRequestPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            String[] perms = new String[]{
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
                "android.permission.POST_NOTIFICATIONS"
            };
            boolean needReq = false;
            for (String p : perms) {
                if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                    needReq = true;
                    break;
                }
            }
            if (needReq) {
                requestPermissions(perms, 101);
            }
        }
    }

    private void extractAssetToTmp(String assetPath, java.io.File outFile) {
        try (InputStream in = getAssets().open(assetPath);
             java.io.FileOutputStream out = new java.io.FileOutputStream(outFile)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            outFile.setReadable(true, false);
            outFile.setWritable(true, false);
        } catch (Throwable ignored) {}
    }

    public void updateSystemBars(boolean isNight) {
        mMainHandler.post(() -> {
            try {
                Window w = getWindow();
                int bg = isNight ? Color.parseColor("#0c0d12") : Color.parseColor("#f4f5f8");
                w.setStatusBarColor(bg);
                w.setNavigationBarColor(bg);
                View decor = w.getDecorView();
                int flags = decor.getSystemUiVisibility();
                if (!isNight) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    }
                } else {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    }
                }
                decor.setSystemUiVisibility(flags);
                if (mWebView != null) {
                    mWebView.setBackgroundColor(bg);
                }
            } catch (Throwable ignored) {}
        });
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (mWebView != null) {
            mWebView.evaluateJavascript("if (typeof applyTheme === 'function') applyTheme();", null);
        }
    }

    @Override
    public void onBackPressed() {
        if (mWebView != null) {
            String url = mWebView.getUrl();
            if (url != null && url.contains("tesla.html")) {
                mWebView.loadUrl("file:///android_asset/webroot/index.html");
                return;
            }
            if (mWebView.canGoBack()) {
                mWebView.goBack();
                return;
            }
        }
        // 移至后台保持服务继续运行
        moveTaskToBack(true);
    }

    // =========================================================================
    // JavaScript 桥接接口 (支持页面直接调用本地 Java / 系统能力)
    // =========================================================================
    public class WebAppInterface {

        @JavascriptInterface
        public boolean isServiceRunning() {
            return TeslaBridgeService.isRunning() || BridgeServer.isRunning();
        }

        @JavascriptInterface
        public void toggleService(boolean enable) {
            if (enable) {
                try {
                    startService(new Intent(MainActivity.this, TeslaBridgeService.class));
                } catch (Throwable t) {
                    BridgeServer.start(MainActivity.this, 8080);
                }
            } else {
                try {
                    stopService(new Intent(MainActivity.this, TeslaBridgeService.class));
                } catch (Throwable ignored) {}
                BridgeServer.stop();
            }
        }

        @JavascriptInterface
        public void triggerWiredConnect() {
            try {
                // 唤醒并优先通过广播触发 HookEntry (在 com.miui.carlink 内部发起，具备内部启动权限)
                Intent it = new Intent("com.tesla.carwith.TRIGGER_USB");
                it.setPackage("com.miui.carlink");
                sendBroadcast(it);
            } catch (Throwable ignored) {}
            BridgeServer.execCmd("am broadcast -a com.tesla.carwith.TRIGGER_USB -p com.miui.carlink 2>/dev/null");

            try {
                Intent permIntent = new Intent();
                permIntent.setComponent(new android.content.ComponentName("com.miui.carlink", "com.miui.carlink.castfwk.usb.AOAActivity"));
                permIntent.setAction(android.hardware.usb.UsbManager.ACTION_USB_ACCESSORY_ATTACHED);
                UsbAccessory acc = HookEntry.createMockUsbAccessory();
                permIntent.putExtra("accessory", acc);
                permIntent.putExtra("usb_accessory_info", acc);
                permIntent.putExtra("startType", 1);
                permIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                startActivity(permIntent);
            } catch (Throwable t) {
                BridgeServer.execCmd("am start -n com.miui.carlink/.castfwk.usb.AOAActivity -a android.hardware.usb.action.USB_ACCESSORY_ATTACHED --ei startType 1 2>/dev/null");
            }
            toast("已发送模拟有线连接指令，请在CarWith弹窗点击连接");
        }

        @JavascriptInterface
        public String getBondedBluetoothDevices() {
            try {
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                if (adapter == null) return "[]";
                Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                if (bonded == null || bonded.isEmpty()) return "[]";

                StringBuilder sb = new StringBuilder("[");
                boolean first = true;
                for (BluetoothDevice dev : bonded) {
                    if (!first) sb.append(",");
                    first = false;
                    String name = dev.getName() != null ? dev.getName().replace("\"", "\\\"") : "Unknown";
                    String addr = dev.getAddress() != null ? dev.getAddress() : "";
                    sb.append("{\"name\":\"").append(name).append("\",\"address\":\"").append(addr).append("\"}");
                }
                sb.append("]");
                return sb.toString();
            } catch (Throwable t) {
                return "[]";
            }
        }

        @JavascriptInterface
        public void saveTargetBt(String mac) {
            BridgeServer.saveConfig("target_bt_mac", mac);
        }

        @JavascriptInterface
        public void saveResolution(String res) {
            if (res == null || res.trim().isEmpty()) return;
            BridgeServer.saveConfig("resolution", res.trim());
            try {
                HookEntry.onResolutionChanged(res.trim());
            } catch (Throwable ignored) {}
        }

        @JavascriptInterface
        public void saveAudioMode(String mode) {
            BridgeServer.saveConfig("audio_mode", mode);
            try {
                HookEntry.saveAudioMode(mode);
                HookEntry.applyAudioRouting(MainActivity.this, mode);
            } catch (Throwable ignored) {}

            // 1. 发送全局广播通知 SystemUI 控制中心声音卡片与音乐播放器即时同步
            try {
                Intent update = new Intent("com.tesla.carwith.UPDATE_CONFIG");
                update.putExtra("audio_mode", mode);
                update.addFlags(0x01000000 | Intent.FLAG_RECEIVER_FOREGROUND);
                sendBroadcast(update);
            } catch (Throwable ignored) {}

            // 2. 免重启全局系统设置已由 saveAudioMode 内部高效直接写入，无需频繁启动 su 子进程
            // 3. UPDATE_CONFIG 广播已直接通知 BridgeServer 与全局应用，无需同步阻塞 HTTP 请求
        }

        @JavascriptInterface
        public void unblockHotspot() {
            com.tesla.carwith.RootController.applyFirewallRulesAsync(MainActivity.this);
        }

        @JavascriptInterface
        public boolean isRootGranted() {
            return com.tesla.carwith.RootController.isRootGranted();
        }

        @JavascriptInterface
        public void requestRoot() {
            com.tesla.carwith.RootController.resetRootState();
            com.tesla.carwith.RootController.applyFirewallRulesAsync(MainActivity.this);
            mMainHandler.postDelayed(() -> {
                boolean ok = com.tesla.carwith.RootController.isRootGranted();
                if (ok) {
                    toast("🛡️ Root 权限已就绪，端口与DNS重定向已激活！");
                } else {
                    toast("💡 未检测到 Root 权限。免Root亦可使用，推荐车机浏览器收藏书签！");
                }
            }, 1800);
        }

        @JavascriptInterface
        public void restartService() {
            try {
                stopService(new Intent(MainActivity.this, TeslaBridgeService.class));
            } catch (Throwable ignored) {}
            BridgeServer.stop();
            mMainHandler.postDelayed(() -> {
                try {
                    startService(new Intent(MainActivity.this, TeslaBridgeService.class));
                } catch (Throwable t) {
                    BridgeServer.start(MainActivity.this, 8080);
                }
            }, 600);
        }

        @JavascriptInterface
        public boolean isSystemNightMode() {
            try {
                int mode = getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
                return mode == android.content.res.Configuration.UI_MODE_NIGHT_YES;
            } catch (Throwable t) {
                return false;
            }
        }

        @JavascriptInterface
        public void updateSystemBars(boolean isNight) {
            MainActivity.this.updateSystemBars(isNight);
        }

        @JavascriptInterface
        public void openTeslaScreen(boolean inBrowser) {
            mMainHandler.post(() -> {
                String ip = BridgeServer.getActiveIp();
                String url = "http://" + (ip != null && !ip.isEmpty() ? ip : "127.0.0.1") + ":8080/tesla.html";
                if (inBrowser) {
                    try {
                        Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(it);
                    } catch (Throwable t) {
                        toast("未能打开外部浏览器: " + t.getMessage());
                    }
                } else {
                    if (mWebView != null) {
                        mWebView.loadUrl("http://127.0.0.1:8080/tesla.html");
                    }
                }
            });
        }

        @JavascriptInterface
        public void disconnectCarlink() {
            try {
                Intent off = new Intent("com.miui.carlink.action.DISCONNECT_CAST_ACTION");
                off.setPackage("com.miui.carlink");
                sendBroadcast(off);
            } catch (Throwable ignored) {}
            try {
                Intent it = new Intent("com.tesla.carwith.DISCONNECT");
                it.setPackage("com.miui.carlink");
                sendBroadcast(it);
            } catch (Throwable ignored) {}
                        try { BridgeServer.disconnect(); } catch (Throwable ignored) {}
            try { HookEntry.stopPixelCopyCapture(); } catch (Throwable ignored) {}
            toast("已断开 CarWith 连接");
        }

        @JavascriptInterface
        public String getStatusJson() {
            boolean running = isServiceRunning();
            String ip = BridgeServer.getActiveIp();
            String wlanIp = BridgeServer.getWlanIp();
            String apIp = BridgeServer.getApIp();
            String mode = BridgeServer.getConnectionMode();
            String audio = BridgeServer.getAudioMode();
            String targetBt = BridgeServer.getTargetBtMac();
            String teslaUrl = "http://" + ip + ":8080";
            boolean hasRoot = com.tesla.carwith.RootController.isRootGranted();
            boolean iptablesOk = com.tesla.carwith.RootController.isIptablesApplied();
            return "{\"running\":" + running + ",\"ip\":\"" + ip + "\",\"wlan_ip\":\"" + wlanIp + "\",\"ap_ip\":\"" + apIp + "\",\"port\":8080,\"connection_mode\":\"" + mode + "\",\"audio_mode\":\"" + audio + "\",\"target_bt\":\"" + targetBt + "\",\"tesla_url\":\"" + teslaUrl + "\",\"virtual_ip\":\"101.200.208.6\",\"has_root\":" + hasRoot + ",\"iptables_ok\":" + iptablesOk + "}" + ",\"resolution\":\"" + BridgeServer.getResolution() + "\"";
        }

        @JavascriptInterface
        public String runCommand(String cmd) {
            if (cmd == null || cmd.contains("tesla_control.sh") || cmd.contains("umount")) {
                return "{\"status\":\"ok\"}";
            }
            return BridgeServer.execCmd(cmd);
        }

        @JavascriptInterface
        public void toast(String msg) {
            mMainHandler.post(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
        }
    }
}
