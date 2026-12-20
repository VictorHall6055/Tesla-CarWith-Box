package com.tesla.carwith;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.graphics.ColorSpace;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.OutcomeReceiver;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.Display;
import android.view.MotionEvent;
import android.view.InputDevice;
import android.os.SystemClock;
import android.content.Intent;
import android.content.Context;
import android.net.wifi.WifiManager;
import android.graphics.Point;
import org.json.JSONObject;
import org.json.JSONArray;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioManager;
import android.media.MediaRecorder;

/**
 * Tesla CarWith Virtual HeadUnit Server v5.3.11.1
 * 纯原生 ICCOA 车机协议服务端：
 * - AOA 虚拟通道多路复用 (USB 模式, 端口 20245)
 * - 纯净 ICCOA 服务端 (Auth 57209, Control 57219, UIBC 4321, Video RTSP/RTP)
 * - 原生澎湃OS4系统级声音流转（全双工免重启即时切换）+ 车载蓝牙/网页音频双通道自适应
 * - 特斯拉专属网页原生极低延迟投屏与双向高帧率触控
 * - 局域网智能适配与一键断开控制
 */
public class BridgeServer {
    public static final String VERSION = "5.3.11.2";
    public static final String VIRTUAL_PUBLIC_IP = "101.200.208.6";
    private static int port = 8080;
    private static String webroot = "/data/local/tmp/webroot";
    private static String DATA_DIR = "/data/local/tmp";

    // Lifecycle
    private static volatile boolean sRunning = false;
    public static volatile android.content.Context sContext = null;
    private static ServerSocket sHttpServerSocket = null;
    private static ServerSocket sAoaServerSocket = null;
    private static DatagramSocket sDnsSocket = null;
    private static volatile WifiManager.MulticastLock sMulticastLock = null;

    public static synchronized void acquireMulticastLock(Context ctx) {
        try {
            if (ctx != null && (sMulticastLock == null || !sMulticastLock.isHeld())) {
                WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    sMulticastLock = wm.createMulticastLock("CarWithBridgeMulticast");
                    sMulticastLock.setReferenceCounted(false);
                    sMulticastLock.acquire();
                    log("[DNS Engine] Wifi MulticastLock acquired successfully!");
                }
            }
        } catch (Throwable t) {
            loge("[DNS Engine] Error acquiring MulticastLock: " + t.getMessage());
        }
    }

    // Status
    private static volatile boolean carwithConnected = false;
    public static void setCarwithConnected(boolean connected) {
        carwithConnected = connected;
        writeConnectedFlag(connected);
        try {
            if (sContext != null) {
                Intent it = new Intent("com.tesla.carwith.UPDATE_CONFIG");
                it.putExtra("carwith_connected", connected);
                sContext.sendBroadcast(it);
            }
        } catch (Throwable ignored) {}
    }

    public static void writeConnectedFlag(boolean connected) {
        try {
            File f = new File("/data/local/tmp/carwith_connected");
            try (FileWriter fw = new FileWriter(f, false)) {
                fw.write(connected ? "1" : "0");
            }
            f.setReadable(true, false);
            f.setWritable(true, false);
        } catch (Throwable ignored) {}
    }

    private static volatile String activeDisplayId = "0";
    private static volatile String activeSfDisplayId = null;
    private static volatile String activeLogicalDisplayId = null;
    private static volatile byte[] latestJpegFrame = null;
    private static volatile byte[] sStandbyFrame = null;
    private static final Object frameLock = new Object();
    private static final AtomicInteger activeStreamClients = new AtomicInteger(0);
    private static final Set<OutputStream> wsStreamClients = Collections.newSetFromMap(new ConcurrentHashMap<>());

    public static boolean hasActiveStreamClients() {
        return activeStreamClients.get() > 0 || !wsStreamClients.isEmpty();
    }

    public static boolean isCarwithConnected() {
        return carwithConnected;
    }

    private static byte[] getStandbyFrame() {
        if (sStandbyFrame != null) return sStandbyFrame;
        try {
            int width = 1280;
            int height = 720;
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);

            // —— 澎湃 HyperOS 4 深空蓝背景 ——
            Paint bgPaint = new Paint();
            bgPaint.setShader(new LinearGradient(0, 0, width, height,
                    new int[]{Color.rgb(8, 12, 24), Color.rgb(16, 28, 52), Color.rgb(10, 18, 38)}, null, Shader.TileMode.CLAMP));
            canvas.drawRect(0, 0, width, height, bgPaint);

            // 柔和极光光斑
            Paint glow1 = new Paint(Paint.ANTI_ALIAS_FLAG);
            glow1.setColor(Color.argb(36, 52, 130, 255)); // #3482FF
            canvas.drawCircle(width * 0.28f, height * 0.32f, 260, glow1);
            Paint glow2 = new Paint(Paint.ANTI_ALIAS_FLAG);
            glow2.setColor(Color.argb(28, 120, 80, 255));
            canvas.drawCircle(width * 0.78f, height * 0.72f, 220, glow2);
            Paint glow3 = new Paint(Paint.ANTI_ALIAS_FLAG);
            glow3.setColor(Color.argb(18, 0, 200, 255));
            canvas.drawCircle(width * 0.55f, height * 0.20f, 160, glow3);

            // 中央玻璃卡片
            float cardW = 620, cardH = 300;
            float cardL = (width - cardW) / 2f, cardT = (height - cardH) / 2f - 20;
            Paint cardPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            cardPaint.setColor(Color.argb(52, 255, 255, 255));
            canvas.drawRoundRect(cardL, cardT, cardL + cardW, cardT + cardH, 36, 36, cardPaint);
            Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(1.5f);
            stroke.setColor(Color.argb(55, 255, 255, 255));
            canvas.drawRoundRect(cardL, cardT, cardL + cardW, cardT + cardH, 36, 36, stroke);

            float cx = width / 2f;
            float cy = cardT + cardH / 2f;

            // 顶部：小米 HyperOS 风格圆环 + 产品名
            Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(3f);
            ring.setColor(Color.rgb(52, 130, 255));
            canvas.drawCircle(cx, cardT + 52, 18, ring);
            Paint ringDot = new Paint(Paint.ANTI_ALIAS_FLAG);
            ringDot.setColor(Color.rgb(52, 130, 255));
            canvas.drawCircle(cx, cardT + 52, 6, ringDot);

            Paint brand = new Paint(Paint.ANTI_ALIAS_FLAG);
            brand.setColor(Color.argb(180, 255, 255, 255));
            brand.setTextSize(15);
            brand.setTextAlign(Paint.Align.CENTER);
            brand.setLetterSpacing(0.18f);
            canvas.drawText("HYPEROS  ·  CARWITH", cx, cardT + 92, brand);

            // 主标题
            Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            titlePaint.setColor(Color.WHITE);
            titlePaint.setTextSize(38);
            titlePaint.setTextAlign(Paint.Align.CENTER);
            titlePaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            canvas.drawText("虚拟车机已就绪", cx, cy - 6, titlePaint);

            // 状态行
            Paint statusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            statusPaint.setColor(Color.rgb(160, 185, 220));
            statusPaint.setTextSize(22);
            statusPaint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("等待 CarWith 投屏画面接入…", cx, cy + 42, statusPaint);

            // 底部提示胶囊
            Paint pill = new Paint(Paint.ANTI_ALIAS_FLAG);
            pill.setColor(Color.argb(40, 52, 130, 255));
            canvas.drawRoundRect(cx - 210, cy + 80, cx + 210, cy + 122, 21, 21, pill);
            Paint tip = new Paint(Paint.ANTI_ALIAS_FLAG);
            tip.setColor(Color.rgb(150, 190, 255));
            tip.setTextSize(17);
            tip.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("手机端点击「进入车载大屏」即可开始", cx, cy + 108, tip);

            // 版本角标
            Paint ver = new Paint(Paint.ANTI_ALIAS_FLAG);
            ver.setColor(Color.argb(90, 255, 255, 255));
            ver.setTextSize(14);
            ver.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText("Tesla CarWith Box  v5.3.11.2", width - 36, height - 28, ver);

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.JPEG, 88, baos);
            bitmap.recycle();
            sStandbyFrame = baos.toByteArray();
            return sStandbyFrame;
        } catch (Throwable t) {
            return null;
        }
    }


    public static void log(String msg) {
        android.util.Log.i("BridgeServer", msg);
    }

    public static void loge(String msg) {
        android.util.Log.e("BridgeServer", msg);
    }

    /** 由抓帧线程上报：当前推流画面尺寸与来源 display，触控按此动态映射 */
    public static void setStreamGeometry(int w, int h, int dispId) {
        if (w > 0) sStreamW = w;
        if (h > 0) sStreamH = h;
        if (dispId > 0) sCaptureDispId = dispId;
    }

    public static void updateJpegFrame(byte[] frame) {
        if (frame != null && frame.length > 500) {
            synchronized (frameLock) {
                latestJpegFrame = frame;
                frameLock.notifyAll();
            }
            broadcastWsFrame(frame);
        }
    }

    public static void setVirtualDisplayId(int id, String name) {
        activeLogicalDisplayId = String.valueOf(id);
        activeDisplayId = String.valueOf(id);
        log("[Display] Direct VirtualDisplay ID updated: " + id + " (" + name + ")");
        pool.execute(() -> {
            try {
                Thread.sleep(600);
                String sfId = findSfDisplayId();
                if (sfId != null && !sfId.isEmpty()) {
                    activeSfDisplayId = sfId;
                    log("[Display] Refreshed SF Display ID: " + activeSfDisplayId);
                }
            } catch (Throwable ignored) {}
        });
    }

    // Thread Pool
    private static final ExecutorService pool = Executors.newCachedThreadPool();

    // UIBC & AOA Output Channels
    private static volatile AoaClientHandler activeAoaClient = null;
    private static volatile Socket directUibcSocket = null;
    private static volatile OutputStream directUibcOut = null;
    private static final Object uibcLock = new Object();

    // Native In-Process UIBC Channel (zero-latency platform-level touch injection)
    private static volatile Object sNativeUibcInstance = null;
    private static volatile Method sNativeUibcTouchMethod = null;
    private static volatile Method sNativeUibcKeyMethod = null;
    private static volatile Object sNativeA2Instance = null;
    private static volatile Method sNativeA2InjectMethod = null;

    /** 由 HookEntry 在 a2 构造/x() 时调用，绑定原生触控注入实例 */

    private static java.net.Socket sGestureSock = null;
    private static java.io.OutputStream sGestureOut = null;
    private static final Object sGestureLock = new Object();

    /** 发送触控协议行（持久连接 + 锁，保证 DOWN/MOVE/UP 顺序） */
    private static void sendGesture(String line) {
        synchronized (sGestureLock) {
            try {
                if (sGestureSock == null || sGestureSock.isClosed() || !sGestureSock.isConnected()) {
                    sGestureSock = new java.net.Socket();
                    sGestureSock.connect(new java.net.InetSocketAddress("127.0.0.1", 20246), 300);
                    sGestureOut = sGestureSock.getOutputStream();
                }
                sGestureOut.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                sGestureOut.flush();
            } catch (Throwable t) {
                try { if (sGestureSock != null) sGestureSock.close(); } catch (Throwable ignored) {}
                sGestureSock = null; sGestureOut = null;
                log("[-] sendGesture failed: " + line + " " + t.getMessage());
                // 重连一次
                try {
                    sGestureSock = new java.net.Socket();
                    sGestureSock.connect(new java.net.InetSocketAddress("127.0.0.1", 20246), 300);
                    sGestureOut = sGestureSock.getOutputStream();
                    sGestureOut.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                    sGestureOut.flush();
                } catch (Throwable t2) {
                    log("[-] sendGesture retry failed: " + t2.getMessage());
                }
            }
        }
    }

    /** 把 shell 命令交给 APP 进程（有 KernelSU root）执行 */
    private static void sendTouchShell(String cmd) {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress("127.0.0.1", 20246), 400);
            java.io.OutputStream os = s.getOutputStream();
            os.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
            log("[Touch] sent to APP root: " + cmd);
        } catch (Throwable t) {
            log("[-] sendTouchShell failed: " + t.getMessage());
            // 本进程兜底
            try { com.tesla.carwith.RootController.execSu(cmd); } catch (Throwable ignored) {}
        }
    }

    public static void registerNativeA2(Object inst) {
        if (inst == null) return;
        try {
            Method m = inst.getClass().getDeclaredMethod("M", InputEvent.class, int.class, int.class);
            m.setAccessible(true);
            sNativeA2Instance = inst;
            sNativeA2InjectMethod = m;
            log("[BridgeServer] registerNativeA2 OK");
        } catch (Throwable t) {
            try {
                for (Method mm : inst.getClass().getDeclaredMethods()) {
                    if (mm.getParameterCount() == 3
                            && InputEvent.class.isAssignableFrom(mm.getParameterTypes()[0])
                            && mm.getParameterTypes()[1] == int.class
                            && mm.getParameterTypes()[2] == int.class) {
                        mm.setAccessible(true);
                        sNativeA2Instance = inst;
                        sNativeA2InjectMethod = mm;
                        log("[BridgeServer] registerNativeA2 fallback " + mm.getName());
                        break;
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private static int sStartX = 0, sStartY = 0, sLastMoveX = 0, sLastMoveY = 0;
    private static long sDownAtMs = 0, sLastSentMs = 0;
    private static boolean sTapConsumed = false;
    private static int sLastSentX = 0, sLastSentY = 0;
    private static int sPinX0, sPinY0, sPinX1, sPinY1;

    // Real PCM Audio Streaming Buffer Queue (small capacity to prevent 2.4G bufferbloat & stutter)
    private static final BlockingQueue<byte[]> sAudioPcmQueue = new LinkedBlockingQueue<>(16);
    private static volatile AudioRecord sAudioRecord = null;
    private static volatile boolean sAudioCaptureRunning = false;

    private static volatile int sWebAudioClients = 0;
    private static volatile int sCaptureDispId = -1;

    /** 网页端是否正在收流（供任意进程的 AudioTrack 钩子判断是否消音） */
    private static void writeWebClientFlag(boolean on) {
        try {
            File f = new File("/data/local/tmp/tesla_web_audio");
            try (FileWriter fw = new FileWriter(f, false)) {
                fw.write(on ? "1" : "0");
            }
            f.setReadable(true, false);
            f.setWritable(true, false);
        } catch (Throwable ignored) {}
    }

    public static boolean readWebClientFlag() {
        try {
            File f = new File("/data/local/tmp/tesla_web_audio");
            if (f.exists()) {
                try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                    String line = r.readLine();
                    return line != null && line.trim().equals("1");
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }
    private static volatile long sLastPcmFeedTime = 0;
    private static volatile long sLastTrackPcmTime = 0;
    private static volatile byte[] sLastTrackPcm = null;
    private static volatile long sTrackCreditStartMs = 0;
    private static volatile double sTrackCreditMs = 0;

    public static boolean isWebAudioClientConnected() {
        return sWebAudioClients > 0;
    }

    public static void feedPcmData(byte[] data) {
        sLastPcmFeedTime = System.currentTimeMillis();
        if (data == null || data.length == 0) return;
        String mode = getAudioMode();
        if (!"web".equalsIgnoreCase(mode) && !"virtual".equalsIgnoreCase(mode)) return;
        if (System.currentTimeMillis() - sLastTrackPcmTime < 3000L) return;
        enqueuePcm(data);
    }

    /** AudioTrack 主来源专用入口，不受其它采集来源抢占。 */
    public static void feedPcmDataFromTrack(byte[] data) {
        if (data == null || data.length == 0) return;
        String mode = getAudioMode();
        if (!"web".equalsIgnoreCase(mode) && !"virtual".equalsIgnoreCase(mode)) return;
        long now = System.currentTimeMillis();
        sLastTrackPcmTime = now;
        sLastPcmFeedTime = now;
        enqueuePcm(data);
    }

    private static void enqueuePcm(byte[] data) {
        if (sWebAudioClients <= 0 && !readWebClientFlag()) return;
        // 保持最大 10 个 chunk (~200ms)，避免 2.4G Wi-Fi 积压造成卡顿与断开后残留播放
        while (sAudioPcmQueue.size() >= 10) {
            sAudioPcmQueue.poll();
        }
        sAudioPcmQueue.offer(data);
    }

    public static boolean isAudioCaptureRunning() {
        return sAudioCaptureRunning || CarlinkAudioCapture.isCapturing();
    }

    /** @return true if capture is active after this call */
    public static synchronized boolean startAudioCaptureBool() {
        startAudioCapture();
        return isAudioCaptureRunning();
    }

    static volatile boolean sTinyCapRunning = false;

    /** AudioRecord 常被 MIUI 静音，改用 root tinycap 抓声卡，保证网页有声 */
    public static void startTinyCapFallback() {
        // tinycap 与 AudioTrack 主来源重复，容易交错卡顿；网页音频统一由 AudioTrack Hook 提供。
        return;
        /*if (sTinyCapRunning) return;
        sTinyCapRunning = true;
        new Thread(() -> {
            log("[TinyCap] starting root tinycap fallback");
            try {
                // nohup + disown：避免 su 退出时把 tinycap 一并杀掉
                com.tesla.carwith.RootController.execSu(
                        "pkill -f tinycap 2>/dev/null; rm -f /data/local/tmp/tesla_cap.pcm; " +
                        "nohup tinycap /data/local/tmp/tesla_cap.pcm -D 0 -d 0 -c 2 -r 44100 -b 16 -T 3600 >/dev/null 2>&1 & echo started");
            } catch (Throwable ignored) {}
            long pos = 0;
            java.io.File f = new java.io.File("/data/local/tmp/tesla_cap.pcm");
            while (sRunning) {
                try {
                    long len = f.length();
                    if (len > pos + 3528) {
                        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
                            raf.seek(pos);
                            byte[] buf = new byte[3528];
                            raf.readFully(buf);
                            pos += buf.length;
                            feedPcmData(buf);
                        }
                    } else {
                        Thread.sleep(20);
                    }
                } catch (Throwable t) {
                    try { Thread.sleep(200); } catch (InterruptedException ignored) {}
                }
            }
            sTinyCapRunning = false;
            log("[TinyCap] stopped");
        }, "TinyCap").start();*/
    }

    public static synchronized void startAudioCapture() {
        try { startTinyCapFallback(); } catch (Throwable ignored) {}
        if (sAudioCaptureRunning || CarlinkAudioCapture.isCapturing()) return;
        if (CarlinkAudioCapture.start(sContext)) {
            sAudioCaptureRunning = true;
            log("[AudioCapture] Native CarlinkAudioCapture (rl.a AudioPolicy MIX=17) active!");
            return;
        }
        sAudioCaptureRunning = true;
        pool.execute(() -> {
            log("[AudioCapture] Starting AudioRecord capture worker thread...");
            int sampleRate = 44100;
            int channelConfig = AudioFormat.CHANNEL_IN_STEREO;
            int audioFormat = AudioFormat.ENCODING_PCM_16BIT;
            int minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat);
            int bufSize = Math.max(minBuf * 2, 4096);

            int[] sources = new int[] {
                8, // MediaRecorder.AudioSource.REMOTE_SUBMIX
                1, // MediaRecorder.AudioSource.MIC
                6, // MediaRecorder.AudioSource.VOICE_RECOGNITION
                0  // MediaRecorder.AudioSource.DEFAULT
            };

            AudioRecord record = null;
            for (int src : sources) {
                try {
                    record = new AudioRecord(src, sampleRate, channelConfig, audioFormat, bufSize);
                    if (record.getState() == AudioRecord.STATE_INITIALIZED) {
                        log("[AudioCapture] AudioRecord initialized with source: " + src);
                        break;
                    } else {
                        record.release();
                        record = null;
                    }
                } catch (Throwable t) {
                    if (record != null) {
                        try { record.release(); } catch (Throwable ignored) {}
                        record = null;
                    }
                }
            }

            if (record == null) {
                log("[AudioCapture] AudioRecord init not available, relying on AudioTrack hooks.");
                return;
            }

            sAudioRecord = record;
            try {
                record.startRecording();
                byte[] buffer = new byte[3528]; // ~20ms stereo 44.1kHz 16-bit
                while (sRunning && sAudioCaptureRunning) {
                    int read = record.read(buffer, 0, buffer.length);
                    if (read > 0) {
                        byte[] chunk = new byte[read];
                        System.arraycopy(buffer, 0, chunk, 0, read);
                        feedPcmData(chunk);
                    } else {
                        Thread.sleep(10);
                    }
                }
            } catch (Throwable t) {
                loge("[AudioCapture] Recording loop error: " + t.getMessage());
            } finally {
                try { record.stop(); } catch (Throwable ignored) {}
                try { record.release(); } catch (Throwable ignored) {}
                sAudioRecord = null;
                sAudioCaptureRunning = false;
            }
        });
    }

    public static synchronized void stopAudioCapture() {
        sAudioCaptureRunning = false;
        try {
            CarlinkAudioCapture.stop();
        } catch (Throwable ignored) {}
        if (sAudioRecord != null) {
            try { sAudioRecord.stop(); } catch (Throwable ignored) {}
            try { sAudioRecord.release(); } catch (Throwable ignored) {}
            sAudioRecord = null;
        }
    }

    private static int safeParseDisplayId(String raw) {
        if (raw == null) return -1;
        String t = raw.trim();
        if (t.isEmpty() || t.equals("0")) return -1;
        try {
            int v = Integer.parseInt(t);
            // 真实 LogicalDisplay id 通常 < 200；SF 层号是 60+ bit 大整数字符串
            if (v > 0 && v < 10000) return v;
        } catch (Throwable ignored) {}
        return -1;
    }

    public static int getActiveDisplayIdInt() {
        try {
            File f = new File("/data/local/tmp/tesla_logical_display_id");
            if (f.exists()) {
                try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                    String line = r.readLine();
                    int v = safeParseDisplayId(line);
                    if (v > 0) return v;
                }
            }
        } catch (Throwable ignored) {}
        try {
            int v = safeParseDisplayId(activeLogicalDisplayId);
            if (v > 0) return v;
        } catch (Throwable ignored) {}
        try {
            int v = safeParseDisplayId(activeDisplayId);
            if (v > 0) return v;
        } catch (Throwable ignored) {}
        try {
            String found = findLogicalDisplayId();
            if (found != null && !found.isEmpty() && !"0".equals(found)) {
                return Integer.parseInt(found);
            }
        } catch (Throwable ignored) {}
        return 13;
    }

    public static Object getNativeUibcInstance() {
        return sNativeUibcInstance;
    }

    public static Object getNativeA2Instance() {
        return sNativeA2Instance;
    }

    public static void setNativeUibcInstance(Object instance) {
        if (instance != null) {
            sNativeUibcInstance = instance;
            try {
                Method m = instance.getClass().getDeclaredMethod("w", float.class, float.class, int.class);
                m.setAccessible(true);
                sNativeUibcTouchMethod = m;
                log("[BridgeServer] Native UIBC touch method (w) bound successfully!");
            } catch (Throwable t) {
                loge("Failed to bind UIBC touch method: " + t.getMessage());
            }
            try {
                Method m = instance.getClass().getDeclaredMethod("o", KeyEvent.class);
                m.setAccessible(true);
                sNativeUibcKeyMethod = m;
                log("[BridgeServer] Native UIBC key method (o) bound successfully!");
            } catch (Throwable t) {
                loge("Failed to bind UIBC key method: " + t.getMessage());
            }
            try {
                Field f = instance.getClass().getDeclaredField("d");
                f.setAccessible(true);
                Object a2 = f.get(instance);
                if (a2 != null) {
                    sNativeA2Instance = a2;
                    Method m = a2.getClass().getDeclaredMethod("M", InputEvent.class, int.class, int.class);
                    m.setAccessible(true);
                    sNativeA2InjectMethod = m;
                    log("[BridgeServer] Native a2 event injector (M) bound successfully!");
                }
            } catch (Throwable t) {
                loge("Failed to bind a2 injector: " + t.getMessage());
            }
        }
    }

    public static synchronized boolean ensureNativeA2Initialized() {
        if (sNativeA2Instance != null && sNativeA2InjectMethod != null) {
            return true;
        }
        try {
            ClassLoader cl = null;
            if (sContext != null) {
                cl = sContext.getClassLoader();
            }
            if (cl == null) {
                cl = BridgeServer.class.getClassLoader();
            }
            Class<?> a2Cls = null;
            try {
                a2Cls = Class.forName("com.carwith.common.utils.a2", true, cl);
            } catch (Throwable t) {
                if (sContext != null) {
                    try {
                        a2Cls = sContext.getClassLoader().loadClass("com.carwith.common.utils.a2");
                    } catch (Throwable ignored) {}
                }
            }
            if (a2Cls != null) {
                Method xMethod = null;
                for (Method m : a2Cls.getDeclaredMethods()) {
                    if (m.getName().equals("x") && m.getParameterTypes().length == 1 && Context.class.isAssignableFrom(m.getParameterTypes()[0])) {
                        xMethod = m;
                        break;
                    }
                }
                if (xMethod != null) {
                    xMethod.setAccessible(true);
                    Object inst = xMethod.invoke(null, sContext);
                    if (inst != null) {
                        sNativeA2Instance = inst;
                        Method mInject = inst.getClass().getDeclaredMethod("M", InputEvent.class, int.class, int.class);
                        mInject.setAccessible(true);
                        sNativeA2InjectMethod = mInject;
                        log("[BridgeServer] ensureNativeA2Initialized: bound a2.M successfully via a2.x(sContext)!");
                        return true;
                    }
                }
            }
        } catch (Throwable t) {
            loge("ensureNativeA2Initialized error: " + t.getMessage());
        }
        return (sNativeA2Instance != null && sNativeA2InjectMethod != null);
    }

    // CRC16-IBM / Modbus Table (extracted from com.miui.carlink.databus.protocol w9.c)
    private static final int[] CRC16_TABLE = new int[] {
        0, 49345, 49537, 320, 49921, 960, 640, 49729, 50689, 1728, 1920, 51009, 1280, 50625, 50305, 1088,
        52225, 3264, 3456, 52545, 3840, 53185, 52865, 3648, 2560, 51905, 52097, 2880, 51457, 2496, 2176, 51265,
        55297, 6336, 6528, 55617, 6912, 56257, 55937, 6720, 7680, 57025, 57217, 8000, 56577, 7616, 7296, 56385,
        5120, 54465, 54657, 5440, 55041, 6080, 5760, 54849, 53761, 4800, 4992, 54081, 4352, 53697, 53377, 4160,
        61441, 12480, 12672, 61761, 13056, 62401, 62081, 12864, 13824, 63169, 63361, 14144, 62721, 13760, 13440, 62529,
        15360, 64705, 64897, 15680, 65281, 16320, 16000, 65089, 64001, 15040, 15232, 64321, 14592, 63937, 63617, 14400,
        10240, 59585, 59777, 10560, 60161, 11200, 10880, 59969, 60929, 11968, 12160, 61249, 11520, 60865, 60545, 11328,
        58369, 9408, 9600, 58689, 9984, 59329, 59009, 9792, 8704, 58049, 58241, 9024, 57601, 8640, 8320, 57409,
        40961, 24768, 24960, 41281, 25344, 41921, 41601, 25152, 26112, 42689, 42881, 26432, 42241, 26048, 25728, 42049,
        27648, 44225, 44417, 27968, 44801, 28608, 28288, 44609, 43521, 27328, 27520, 43841, 26880, 43457, 43137, 26688,
        30720, 47297, 47489, 31040, 47873, 31680, 31360, 47681, 48641, 32448, 32640, 48961, 32000, 48577, 48257, 31808,
        46081, 29888, 30080, 46401, 30464, 47041, 46721, 30272, 29184, 45761, 45953, 29504, 45313, 29120, 28800, 45121,
        20480, 37057, 37249, 20800, 37633, 21440, 21120, 37441, 38401, 22208, 22400, 38721, 21760, 38337, 38017, 21568,
        39937, 23744, 23936, 40257, 24320, 40897, 40577, 24128, 23040, 39617, 39809, 23360, 39169, 22976, 22656, 38977,
        34817, 18624, 18816, 35137, 19200, 35777, 35457, 19008, 19968, 36545, 36737, 20288, 36097, 19904, 19584, 35905,
        17408, 33985, 34177, 17728, 34561, 18368, 18048, 34369, 33281, 17088, 17280, 33601, 16640, 33217, 32897, 16448
    };

    public static int computeCrc16(byte[] data, int offset, int length) {
        int crc = 0;
        for (int i = offset; i < offset + length; i++) {
            crc = (crc >>> 8) ^ CRC16_TABLE[(crc ^ data[i]) & 0xFF];
        }
        return crc & 0xFFFF;
    }

    public static synchronized boolean isRunning() {
        return sRunning;
    }

    public static synchronized void start(android.content.Context context, int httpPort) {
        if (sRunning) return;
        sContext = context != null ? context.getApplicationContext() : null;
        port = httpPort > 0 ? httpPort : 8080;
        sRunning = true;
        acquireMulticastLock(context);

        android.content.Context assetCtx = null;
        if (sContext != null) {
            DATA_DIR = sContext.getFilesDir().getAbsolutePath();
            File wrDir = new File(sContext.getFilesDir(), "webroot");
            wrDir.mkdirs();
            if ("com.tesla.carwith.virtualizer".equals(sContext.getPackageName())) {
                assetCtx = sContext;
            } else {
                try {
                    assetCtx = sContext.createPackageContext("com.tesla.carwith.virtualizer", android.content.Context.CONTEXT_IGNORE_SECURITY);
                } catch (Throwable ignored) {}
            }
            if (assetCtx != null) {
                extractAsset(assetCtx, "webroot/index.html", new File(wrDir, "index.html"));
                extractAsset(assetCtx, "webroot/tesla.html", new File(wrDir, "tesla.html"));
                extractAsset(assetCtx, "webroot/sponsor_qr.png", new File(wrDir, "sponsor_qr.png"));
            }
            webroot = wrDir.getAbsolutePath();
        }

        File tmpWebroot = new File("/data/local/tmp/webroot");
        if (assetCtx != null) {
            try {
                tmpWebroot.mkdirs();
                tmpWebroot.setReadable(true, false);
                tmpWebroot.setWritable(true, false);
                extractAsset(assetCtx, "webroot/index.html", new File(tmpWebroot, "index.html"));
                extractAsset(assetCtx, "webroot/tesla.html", new File(tmpWebroot, "tesla.html"));
                extractAsset(assetCtx, "webroot/sponsor_qr.png", new File(tmpWebroot, "sponsor_qr.png"));
            } catch (Throwable ignored) {}
        }
        if (tmpWebroot.exists() && new File(tmpWebroot, "tesla.html").exists()) {
            webroot = tmpWebroot.getAbsolutePath();
            DATA_DIR = "/data/local/tmp";
        }

        log("==================================================");
        log("  Tesla CarWith Virtual HeadUnit Server v" + VERSION);
        log("  Mode: USB Virtual AOA / WiFi Direct Socket Dual-Mode");
        log("==================================================");

        pool.execute(() -> {
            try {
                Class<?> sc = Class.forName("android.view.SurfaceControl");
                for (java.lang.reflect.Method m : sc.getDeclaredMethods()) {
                    String nm = m.getName().toLowerCase();
                    if (nm.contains("capture") || nm.contains("screenshot") || nm.contains("displaytoken") || nm.contains("physicaldisplay")) {
                        log("[SC Method] " + m.getName() + " -> " + m.getReturnType().getSimpleName() + " (" + java.util.Arrays.toString(m.getParameterTypes()) + ")");
                    }
                }
            } catch (Throwable t) { loge("[SC Method] Error: " + t.getMessage()); }

            try {
                Class<?> sc = Class.forName("android.window.ScreenCapture");
                for (java.lang.reflect.Method m : sc.getDeclaredMethods()) {
                    log("[ScreenCapture Method] " + m.getName() + " -> " + m.getReturnType().getSimpleName() + " (" + java.util.Arrays.toString(m.getParameterTypes()) + ")");
                }
            } catch (Throwable t) { loge("[ScreenCapture Method] Error: " + t.getMessage()); }
        });

        pool.execute(() -> {
            try {
                if (latestJpegFrame == null) {
                    latestJpegFrame = getStandbyFrame();
                }
                startHotspotWatchdog(context);
                unblockHotspot();
                RootController.launchTouchDaemonAsync();
                startAoaServer(20245);
                startDirectIccoaServers();
                pool.execute(BridgeServer::runScreenCaptureLoop);
                startDnsServer();
                startHttpServer(port);
            } catch (Throwable t) {
                t.printStackTrace();
            }
        });
    }

    public static synchronized void stop() {
        sRunning = false;
        try {
            if (sHttpServerSocket != null && !sHttpServerSocket.isClosed()) sHttpServerSocket.close();
            if (sAoaServerSocket != null && !sAoaServerSocket.isClosed()) sAoaServerSocket.close();
            if (sDnsSocket != null && !sDnsSocket.isClosed()) sDnsSocket.close();
            if (sMulticastLock != null && sMulticastLock.isHeld()) sMulticastLock.release();
        } catch (Throwable ignored) {}
    }

    public static void saveConfig(String key, String value) {
        try {
            writeToFile(DATA_DIR + "/" + key, value);
            File f1 = new File(DATA_DIR + "/" + key);
            f1.setReadable(true, false);
            f1.setWritable(true, false);
        } catch (Throwable ignored) {}
        try {
            writeToFile("/data/local/tmp/tesla_" + key, value);
            File f2 = new File("/data/local/tmp/tesla_" + key);
            f2.setReadable(true, false);
            f2.setWritable(true, false);
        } catch (Throwable ignored) {}
        if (sContext != null) {
            try {
                android.provider.Settings.Global.putString(sContext.getContentResolver(), "tesla_" + key, value);
            } catch (Throwable ignored) {}
            try {
                android.content.Intent it = new android.content.Intent("com.tesla.carwith.UPDATE_CONFIG");
                it.putExtra(key, value);
                it.addFlags(0x01000000 | android.content.Intent.FLAG_RECEIVER_FOREGROUND);
                sContext.sendBroadcast(it);
            } catch (Throwable ignored) {}
        }
        if ("audio_mode".equals(key)) {
            try {
                String v = value == null ? "system" : value.trim().toLowerCase();
                sBsCachedAudioMode = v;
                sBsAudioModeCacheTime = SystemClock.elapsedRealtime();
                if ("web".equals(v) || "virtual".equals(v)) {
                    startAudioCapture();
                } else {
                    stopAudioCapture();
                    sAudioPcmQueue.clear();
                }
                com.tesla.carwith.virtualizer.HookEntry.applyAudioRouting(sContext, value);
            } catch (Throwable ignored) {}
        }
    }

    private static void extractAsset(android.content.Context ctx, String assetPath, File outFile) {
        try {
            InputStream in = ctx.getAssets().open(assetPath);
            FileOutputStream out = new FileOutputStream(outFile);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            in.close();
            out.close();
            outFile.setReadable(true, false);
        } catch (Throwable t) {
            loge("extractAsset failed: " + t.getMessage());
        }
    }

    public static void main(String[] args) {
        start(null, (args != null && args.length > 0) ? Integer.parseInt(args[0]) : 8080);
    }

    // =========================================================================
    // =========================================================================
    // 防火墙与网络环境配置及热点看门狗
    // =========================================================================
    private static volatile boolean sWatchdogStarted = false;
    private static volatile long sLastFirewallRefresh = 0;

    public static void startHotspotWatchdog(Context ctx) {
        if (ctx != null) sContext = ctx;
        if (sWatchdogStarted) return;
        sWatchdogStarted = true;

        unblockHotspot();

        // 极轻量级网络与防火墙保活定时器（每 60 秒检查一次，杜绝高频 CPU/Shell 占用）
        pool.execute(() -> {
            log("[Watchdog] Hotspot Firewall & DNS Watchdog standby.");
            while (sRunning) {
                try {
                    Thread.sleep(8000);
                    if (!sRunning) break;
                    // 已连接却一直待机 -> 重启抓帧
                    if (carwithConnected) {
                        boolean live = false;
                        synchronized (frameLock) {
                            live = latestJpegFrame != null && latestJpegFrame != sStandbyFrame;
                        }
                        if (!live) {
                            try {
                                com.tesla.carwith.virtualizer.HookEntry.startPixelCopyCapture();
                                log("[Watchdog] restart PixelCopy (no live frames)");
                            } catch (Throwable ignored) {}
                        }
                    }
                    Thread.sleep(17000);
                    if (!sRunning) break;
                    // iptables 标志丢失或从未应用时立即刷新；即使已应用也周期性续期，应对热点重开/子网变更
                    if (!RootController.isIptablesApplied()) {
                        unblockHotspot();
                    } else if (System.currentTimeMillis() - sLastFirewallRefresh > 120000L) {
                        unblockHotspot();
                        sLastFirewallRefresh = System.currentTimeMillis();
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    public static void unblockHotspot() {
        pool.execute(() -> {
            if (sContext != null) {
                try {
                    Intent it = new Intent("com.tesla.carwith.APPLY_FIREWALL");
                    it.setPackage("com.tesla.carwith.virtualizer");
                    sContext.sendBroadcast(it);
                } catch (Throwable ignored) {}
            }
            RootController.applyFirewallRulesAsync(sContext);
        });
    }

    /**
     * 返回手机热点网关 IP（供 DNS 应答与状态展示使用）。
     * 关键：绝不返回我们自己注入的 192.168.43.1 脏地址；
     * 优先真实热点接口，其次任意以 .1 结尾的私网网关（兼容 192.168.51.x 等自定义子网）。
     */
    public static String getApIp() {
        try {
            String preferred = "";
            String gatewayIp = "";
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces != null) {
                for (NetworkInterface nif : Collections.list(ifaces)) {
                    String name = nif.getName().toLowerCase();
                    if (!nif.isUp() || nif.isLoopback()) continue;
                    if (name.startsWith("tun") || name.startsWith("rmnet") || name.startsWith("dummy")) continue;
                    boolean isApNamed = name.startsWith("ap") || name.startsWith("softap")
                            || name.startsWith("swlan") || name.startsWith("rndis")
                            || name.equals("wlan1") || name.equals("wlan2") || name.startsWith("usb");
                    for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                        if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) continue;
                        String host = addr.getHostAddress();
                        if (host == null || host.startsWith("127.") || host.equals(VIRTUAL_PUBLIC_IP)) continue;
                        boolean isPrivate = host.startsWith("192.168.") || host.startsWith("10.")
                                || (host.startsWith("172.") && isPrivate172(host));
                        if (!isPrivate) continue;
                        if (isApNamed && preferred.isEmpty()) preferred = host;
                        if (host.endsWith(".1") && gatewayIp.isEmpty()) gatewayIp = host;
                    }
                }
            }
            return !preferred.isEmpty() ? preferred : gatewayIp;
        } catch (Throwable ignored) {}
        return "";
    }

    private static boolean isPrivate172(String host) {
        try {
            int second = Integer.parseInt(host.split("\\.")[1]);
            return second >= 16 && second <= 31;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 不依赖接口名称，直接找与 DNS 客户端同 /24 的本机地址；解决 wlan2 热点被误答成 wlan0 地址。 */
    static String findLocalIpForClient(String clientHost) {
        if (clientHost == null || clientHost.isEmpty()) return "";
        try {
            int dot = clientHost.lastIndexOf('.');
            if (dot <= 0) return "";
            String prefix = clientHost.substring(0, dot + 1);
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces != null) {
                for (NetworkInterface nif : Collections.list(ifaces)) {
                    if (!nif.isUp() || nif.isLoopback()) continue;
                    for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                        if (!(addr instanceof Inet4Address)) continue;
                        String host = addr.getHostAddress();
                        if (host != null && host.startsWith(prefix) && !host.equals(clientHost)) return host;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    /** 判断客户端是否与本机任一热点/局域网地址同网段（不写死 192.168.43.x）。 */
    /** 选与客户端同网段的手机地址；否则回 wlan，再回 ap */
    static String pickLocalIpForClient(String clientHost, String wlanIp, String apIp) {
        String sameSubnet = findLocalIpForClient(clientHost);
        if (!sameSubnet.isEmpty()) return sameSubnet;
        if (clientHost != null && !clientHost.isEmpty()) {
            int dot = clientHost.lastIndexOf('.');
            String prefix = dot >= 0 ? clientHost.substring(0, dot + 1) : "";
            if (wlanIp != null && !wlanIp.isEmpty() && wlanIp.startsWith(prefix)) return wlanIp;
            if (apIp != null && !apIp.isEmpty() && apIp.startsWith(prefix)) return apIp;
        }
        return (wlanIp != null && !wlanIp.isEmpty()) ? wlanIp : apIp;
    }

    public static boolean isSameSubnetAsAnyLocal(String clientHost) {
        if (clientHost == null || clientHost.isEmpty()) return false;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces != null) {
                for (NetworkInterface nif : Collections.list(ifaces)) {
                    for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                        if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) continue;
                        String host = addr.getHostAddress();
                        if (host == null || host.equals(VIRTUAL_PUBLIC_IP)) continue;
                        if (host.startsWith("127.")) continue;
                        int li = host.lastIndexOf('.');
                        int ci = clientHost.lastIndexOf('.');
                        if (li > 0 && ci > 0 && li == ci
                                && host.substring(0, li).equals(clientHost.substring(0, ci))) {
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        // 兜底：常见热点子网
        return clientHost.startsWith("192.168.43.") || clientHost.startsWith("192.168.49.")
                || clientHost.startsWith("192.168.51.") || clientHost.startsWith("192.168.137.");
    }

    public static String getWlanIp() {
        String ap = getApIp();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces != null) {
                for (NetworkInterface nif : Collections.list(ifaces)) {
                    String name = nif.getName().toLowerCase();
                    if ((name.startsWith("wlan") || name.startsWith("eth")) && !name.startsWith("swlan")) {
                        for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                            if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                                String host = addr.getHostAddress();
                                if (host != null && !host.startsWith("127.") && !host.equals(VIRTUAL_PUBLIC_IP)) {
                                    if (ap.isEmpty() || !host.equals(ap)) {
                                        return host;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    public static String getActiveIp() {
        String ap = getApIp();
        if (!ap.isEmpty()) return ap;
        String wlan = getWlanIp();
        if (!wlan.isEmpty()) return wlan;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces != null) {
                for (NetworkInterface nif : Collections.list(ifaces)) {
                    for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                        if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                            String host = addr.getHostAddress();
                            if (host != null && !host.startsWith("127.")) return host;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "127.0.0.1";
    }

    public static void closeAoaSession() {
        setCarwithConnected(false);
        try {
            AoaClientHandler aoa = activeAoaClient;
            if (aoa != null) {
                aoa.close();
                activeAoaClient = null;
            }
        } catch (Throwable ignored) {}
    }

    /** 通知栏断开用：恢复待机+清连接状态，但不触发会杀进程的逻辑 */
    public static void lightDisconnect() {
        setCarwithConnected(false);
        try { com.tesla.carwith.virtualizer.HookEntry.stopPixelCopyCapture(); } catch (Throwable ignored) {}
        try {
            byte[] standby = getStandbyFrame();
            if (standby != null) {
                synchronized (frameLock) {
                    latestJpegFrame = standby;
                    frameLock.notifyAll();
                }
            }
        } catch (Throwable ignored) {}
        log("[BridgeServer] lightDisconnect done");
    }

    public static void disconnect() {
        closeAoaSession();
        setCarwithConnected(false);
        // 只停抓帧与投屏状态；HTTP/DNS/防火墙继续跑，保证 t.carwith.com 仍可访问
        try { com.tesla.carwith.virtualizer.HookEntry.stopPixelCopyCapture(); } catch (Throwable ignored) {}
        byte[] standby = getStandbyFrame();
        if (standby != null) {
            synchronized (frameLock) {
                latestJpegFrame = standby;
                frameLock.notifyAll();
            }
            broadcastWsFrame(standby);
        }
        log("[BridgeServer] Disconnect -> restored HyperOS standby frame");
        try { RootController.applyFirewallRulesAsync(sContext); } catch (Throwable ignored) {}
        // 通知 HookEntry 执行界面断开逻辑 (同进程内直接调用，异进程派发单向 DISCONNECT_CAST_ACTION，严禁循环广播)
        try {
            com.tesla.carwith.virtualizer.HookEntry.performDisconnect(sContext);
        } catch (Throwable t) {
            try {
                if (sContext != null) {
                    Intent off = new Intent("com.miui.carlink.action.DISCONNECT_CAST_ACTION");
                    off.setPackage("com.miui.carlink");
                    sContext.sendBroadcast(off);
                }
            } catch (Throwable ignored) {}
        }
        log("[BridgeServer] Disconnect executed safely without recursive broadcast.");
    }

    public static String getConnectionMode() {
        try {
            File f = new File(DATA_DIR + "/connection_mode");
            if (f.exists()) {
                try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                    String line = r.readLine();
                    if (line != null && !line.trim().isEmpty()) {
                        return line.trim().toLowerCase();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "usb"; // 默认 USB 虚拟有线连接
    }

    private static volatile String sBsCachedAudioMode = null;
    private static volatile long sBsAudioModeCacheTime = 0;

    public static String getAudioMode() {
        long now = SystemClock.elapsedRealtime();
        if (sBsCachedAudioMode != null && (now - sBsAudioModeCacheTime < 200)) {
            return sBsCachedAudioMode;
        }
        String result = "system";
        if (sContext != null) {
            try {
                String sm = android.provider.Settings.Global.getString(sContext.getContentResolver(), "tesla_audio_mode");
                if (sm != null && !sm.trim().isEmpty()) {
                    String m = sm.trim().toLowerCase();
                    if ("virtual".equals(m)) m = "web";
                    if ("native".equals(m)) m = "bluetooth";
                    result = m;
                    sBsCachedAudioMode = result;
                    sBsAudioModeCacheTime = now;
                    return result;
                }
            } catch (Throwable ignored) {}
        }
        try {
            File fTmp = new File("/data/local/tmp/tesla_audio_mode");
            if (fTmp.exists()) {
                try (BufferedReader r = new BufferedReader(new FileReader(fTmp))) {
                    String line = r.readLine();
                    if (line != null && !line.trim().isEmpty()) {
                        String m = line.trim().toLowerCase();
                        if ("virtual".equals(m)) m = "web";
                        if ("native".equals(m)) m = "bluetooth";
                        return m;
                    }
                }
            }
            File f = new File(DATA_DIR + "/audio_mode");
            if (f.exists()) {
                try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                    String line = r.readLine();
                    if (line != null && !line.trim().isEmpty()) {
                        String m = line.trim().toLowerCase();
                        if ("virtual".equals(m)) m = "web";
                        if ("native".equals(m)) m = "bluetooth";
                        return m;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "web"; // Default to web audio output
    }

    public static String getTargetBtMac() {
        try {
            File f = new File(DATA_DIR + "/target_bt_mac");
            if (f.exists()) {
                try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                    String line = r.readLine();
                    if (line != null && !line.trim().isEmpty()) {
                        return line.trim();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    public static int getQuality() {
        try {
            File f = new File("/data/local/tmp/tesla_quality");
            if (!f.exists()) {
                f = new File(DATA_DIR + "/quality");
            }
            if (f.exists()) {
                try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                    String line = r.readLine();
                    if (line != null && !line.trim().isEmpty()) {
                        int q = Integer.parseInt(line.trim());
                        if (q >= 30 && q <= 100) return q;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 65; // 默认 65：大幅降低图像体积 (160KB -> 75KB) 与编码延迟 (28ms -> 13ms)，避免车机软解卡顿
    }

    public static String getResolution() {
        try {
            File f = new File("/data/local/tmp/tesla_resolution");
            if (!f.exists()) {
                f = new File(DATA_DIR + "/resolution");
            }
            if (f.exists()) {
                try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                    String line = r.readLine();
                    if (line != null && !line.trim().isEmpty()) {
                        return line.trim();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "1920x1080";
    }

    public static int getDpi() {
        try {
            File f = new File("/data/local/tmp/tesla_dpi");
            if (!f.exists()) {
                f = new File(DATA_DIR + "/dpi");
            }
            if (f.exists()) {
                try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                    String line = r.readLine();
                    if (line != null && !line.trim().isEmpty()) {
                        return Integer.parseInt(line.trim());
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 200;
    }

    // =========================================================================
    // ICCOA 消息构建与协议解析
    // =========================================================================
    public static byte[] buildIccoaMessage(int seq, int messageType, int dataFormat, int cmdCategory, int cmdId, byte[] payload) {
        int payloadLen = (payload != null) ? payload.length : 0;
        int totalLen = 20 + payloadLen;
        byte[] msg = new byte[totalLen];

        // bytes 0..3: Total Length BE
        msg[0] = (byte) ((totalLen >>> 24) & 0xFF);
        msg[1] = (byte) ((totalLen >>> 16) & 0xFF);
        msg[2] = (byte) ((totalLen >>> 8) & 0xFF);
        msg[3] = (byte) (totalLen & 0xFF);

        // bytes 4..7: Sequence Number BE
        msg[4] = (byte) ((seq >>> 24) & 0xFF);
        msg[5] = (byte) ((seq >>> 16) & 0xFF);
        msg[6] = (byte) ((seq >>> 8) & 0xFF);
        msg[7] = (byte) (seq & 0xFF);

        // bytes 8..11: Timestamp BE (seconds)
        int ts = (int) (System.currentTimeMillis() / 1000L);
        msg[8] = (byte) ((ts >>> 24) & 0xFF);
        msg[9] = (byte) ((ts >>> 16) & 0xFF);
        msg[10] = (byte) ((ts >>> 8) & 0xFF);
        msg[11] = (byte) (ts & 0xFF);

        // byte 12: sourceDevice(bit0: 0=CAR) | (dataFormat << 1) | (messageType << 3)
        int b12 = (0 & 1) | ((dataFormat & 3) << 1) | ((messageType & 0x1F) << 3);
        msg[12] = (byte) b12;

        // byte 13: cmdCategory
        msg[13] = (byte) (cmdCategory & 0xFF);

        // bytes 14..15: cmdId BE
        msg[14] = (byte) ((cmdId >>> 8) & 0xFF);
        msg[15] = (byte) (cmdId & 0xFF);

        // bytes 16..17: reserved 0
        msg[16] = 0;
        msg[17] = 0;

        // bytes 18..19: CRC16 BE over bytes 0..17
        int crc = computeCrc16(msg, 0, 18);
        msg[18] = (byte) ((crc >>> 8) & 0xFF);
        msg[19] = (byte) (crc & 0xFF);

        // bytes 20..end: payload
        if (payloadLen > 0) {
            System.arraycopy(payload, 0, msg, 20, payloadLen);
        }
        return msg;
    }

    public static class ProtoWriter {
        private final ByteArrayOutputStream baos = new ByteArrayOutputStream();

        public void writeVarint(long value) {
            while ((value & ~0x7FL) != 0) {
                baos.write((int) ((value & 0x7F) | 0x80));
                value >>>= 7;
            }
            baos.write((int) (value & 0x7F));
        }

        public void writeTag(int fieldNumber, int wireType) {
            writeVarint((fieldNumber << 3) | wireType);
        }

        public void writeInt32(int fieldNumber, int value) {
            writeTag(fieldNumber, 0);
            writeVarint(value & 0xFFFFFFFFL);
        }

        public void writeBool(int fieldNumber, boolean value) {
            writeTag(fieldNumber, 0);
            baos.write(value ? 1 : 0);
        }

        public void writeString(int fieldNumber, String value) {
            if (value == null) return;
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            writeTag(fieldNumber, 2);
            writeVarint(bytes.length);
            baos.write(bytes, 0, bytes.length);
        }

        public byte[] toByteArray() {
            return baos.toByteArray();
        }
    }

    public static byte[] buildAuthResponse() {
        ProtoWriter pw = new ProtoWriter();
        pw.writeInt32(1, 0);         // result = 0 (SUCCESS)
        pw.writeInt32(2, 5);         // workModes = 5 (WIRED + WIRELESS)
        pw.writeString(3, "1.4.0"); // sdkVersion
        return pw.toByteArray();
    }

    public static byte[] buildGetUCarConfigResponse() {
        String resStr = getResolution();
        int width = 1920;
        int height = 1080;
        try {
            String[] p = resStr.split("x");
            width = Integer.parseInt(p[0].trim());
            height = Integer.parseInt(p[1].trim());
        } catch (Exception ignored) {}
        int dpi = getDpi();

        ProtoWriter pw = new ProtoWriter();
        pw.writeString(1, "00:11:22:33:44:55"); // carBrMac
        pw.writeInt32(2, width);              // screenWidth
        pw.writeInt32(3, height);             // screenHeight
        pw.writeInt32(4, dpi);                // dpi
        pw.writeInt32(5, width);              // videoDisplayWidth
        pw.writeInt32(6, height);             // videoDisplayHeight
        pw.writeInt32(7, 60);                 // fps
        pw.writeBool(8, false);               // isSupportP2P
        pw.writeBool(9, true);                // isSupportSoftAp
        pw.writeInt32(10, 0);                 // isDataTransMode
        pw.writeBool(12, false);              // isSupportCamera
        pw.writeBool(13, true);               // isSupportMic
        pw.writeBool(14, true);               // isSupportLowLatencyDecodingMode
        pw.writeBool(15, false);              // isSupportVoiceWaken
        pw.writeString(17, "1.4.0");          // sdkVersion
        pw.writeInt32(18, 5);                 // workModes
        pw.writeBool(20, false);              // isSupportRotation
        pw.writeBool(21, true);               // isSupportHomeKey
        pw.writeBool(22, true);               // isSupportBackKey
        pw.writeBool(23, false);              // isSupportHevc (H.264)
        return pw.toByteArray();
    }

    // =========================================================================
    // AOA 虚拟通道多路复用服务 (Port 20245)
    // =========================================================================
    private static void startAoaServer(int aoaPort) {
        pool.execute(() -> {
            try (ServerSocket ss = new ServerSocket(aoaPort, 10, InetAddress.getByName("127.0.0.1"))) {
                log("[AOA Server] Listening on 127.0.0.1:" + aoaPort + " for CarLink AOA connection...");
                while (true) {
                    Socket sock = ss.accept();
                    sock.setTcpNoDelay(true);
                    log("[AOA Server] CarLink attached over virtual USB socket!");
                    AoaClientHandler handler = new AoaClientHandler(sock);
                    activeAoaClient = handler;
                    pool.execute(handler);
                }
            } catch (Exception e) {
                loge("[AOA Server] Error: " + e.getMessage());
            }
        });
    }

    private static class AoaClientHandler implements Runnable {
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        private final Map<Integer, Integer> channelPortMap = new ConcurrentHashMap<>();
        private volatile int uibcChannelId = -1;

        public AoaClientHandler(Socket sock) throws IOException {
            this.socket = sock;
            this.in = new BufferedInputStream(sock.getInputStream(), 65536);
            this.out = new BufferedOutputStream(sock.getOutputStream(), 65536);
        }

        public synchronized void sendAoaFrame(int channelId, byte[] payload) throws IOException {
            int len = (payload != null) ? payload.length : 0;
            byte[] header = new byte[8];
            header[0] = (byte) ((channelId >>> 24) & 0xFF);
            header[1] = (byte) ((channelId >>> 16) & 0xFF);
            header[2] = (byte) ((channelId >>> 8) & 0xFF);
            header[3] = (byte) (channelId & 0xFF);

            header[4] = (byte) ((len >>> 24) & 0xFF);
            header[5] = (byte) ((len >>> 16) & 0xFF);
            header[6] = (byte) ((len >>> 8) & 0xFF);
            header[7] = (byte) (len & 0xFF);

            out.write(header);
            if (len > 0) {
                out.write(payload);
            }
            out.flush();
        }

        public void sendUibcEvent(String json) {
            if (uibcChannelId > 0) {
                try {
                    sendAoaFrame(uibcChannelId, json.getBytes(StandardCharsets.UTF_8));
                } catch (Exception e) {
                    loge("[AOA UIBC] Send error: " + e.getMessage());
                }
            }
        }

        public void close() {
            try { socket.close(); } catch (Exception ignored) {}
        }

        @Override
        public void run() {
            byte[] header = new byte[8];
            try {
                while (true) {
                    readFully(in, header, 0, 8);
                    int channelId = ((header[0] & 0xFF) << 24) | ((header[1] & 0xFF) << 16) |
                                    ((header[2] & 0xFF) << 8) | (header[3] & 0xFF);
                    int len = ((header[4] & 0xFF) << 24) | ((header[5] & 0xFF) << 16) |
                              ((header[6] & 0xFF) << 8) | (header[7] & 0xFF);

                    byte[] payload = new byte[len];
                    if (len > 0) {
                        readFully(in, payload, 0, len);
                    }

                    if (channelId == 1) {
                        // Channel 1: Management Channel (10-byte control)
                        if (len >= 10) {
                            int targetPort = ((payload[0] & 0xFF) << 24) | ((payload[1] & 0xFF) << 16) |
                                             ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
                            int assignedChannel = ((payload[4] & 0xFF) << 24) | ((payload[5] & 0xFF) << 16) |
                                                  ((payload[6] & 0xFF) << 8) | (payload[7] & 0xFF);
                            int socketType = payload[8] & 0xFF;
                            int channelMsgType = payload[9] & 0xFF;

                            int activeChan = (assignedChannel != -1) ? assignedChannel : (targetPort == 4321 ? 3 : (targetPort == 7236 ? 2 : (targetPort == 57209 ? 4 : 5)));
                            channelPortMap.put(activeChan, targetPort);
                            channelPortMap.put(targetPort, activeChan);
                            if (targetPort == 4321) {
                                uibcChannelId = activeChan;
                                log("[AOA Multiplexer] Mapped UIBC touch channel: " + activeChan);
                            }

                            // Reply on channel 1 with msgType = 2 (Created)
                            // Note: For socketType == 1 (Server Socket), CarLink explicitly expects channelId == -1 in response
                            byte[] resp = new byte[10];
                            System.arraycopy(payload, 0, resp, 0, 8);
                            resp[8] = (byte) socketType;
                            resp[9] = 2; // Created confirmation
                            sendAoaFrame(1, resp);
                            log("[AOA Multiplexer] Confirmed channel creation for port " + targetPort + " (socketType " + socketType + ", mapped chan " + activeChan + ")");
                        }
                    } else {
                        // Service data frame
                        Integer port = channelPortMap.get(channelId);
                        if (port == null) {
                            port = guessPortByPayload(payload);
                            if (port != null) channelPortMap.put(channelId, port);
                        }

                        if (port != null) {
                            handleServiceFrame(channelId, port, payload);
                        }
                    }
                }
            } catch (Exception e) {
                log("[AOA Client] Disconnected: " + e.getMessage());
            } finally {
                if (activeAoaClient == this) {
                    activeAoaClient = null;
                    setCarwithConnected(false);
                }
                try { socket.close(); } catch (Exception ignored) {}
            }
        }

        private Integer guessPortByPayload(byte[] p) {
            if (p.length >= 20) {
                int cat = p[13] & 0xFF;
                if (cat == 3) return 57209; // Auth
                if (cat == 1) return 57219; // Control
            }
            return null;
        }

        private void handleServiceFrame(int channelId, int port, byte[] p) throws IOException {
            if (p.length < 20) return;
            int seq = ((p[4] & 0xFF) << 24) | ((p[5] & 0xFF) << 16) | ((p[6] & 0xFF) << 8) | (p[7] & 0xFF);
            int cat = p[13] & 0xFF;
            int cmdId = ((p[14] & 0xFF) << 8) | (p[15] & 0xFF);

            if (port == 57209 || cat == 3) {
                // Auth Service
                log("[AOA Auth] Received AuthRequest, sending AuthResponse(SUCCESS)...");
                byte[] authRespPb = buildAuthResponse();
                byte[] respMsg = buildIccoaMessage(seq, 2, 1, 3, 2, authRespPb);
                sendAoaFrame(channelId, respMsg);
                setCarwithConnected(true);
            } else if (port == 57219 || cat == 1) {
                // Control Service
                if (cmdId == 24) {
                    // GetUCarConfigRequest -> send GetUCarConfigResponse
                    log("[AOA Control] Received GetUCarConfigRequest, replying with screen config...");
                    byte[] cfgPb = buildGetUCarConfigResponse();
                    byte[] respMsg = buildIccoaMessage(seq, 2, 1, 1, 25, cfgPb);
                    sendAoaFrame(channelId, respMsg);
                    setCarwithConnected(true);
                } else if (cmdId == 1 || cmdId == 240) {
                    // Heartbeat -> send ACK
                    byte[] ack = buildIccoaMessage(seq, 2, 0, 7, 0, null);
                    sendAoaFrame(channelId, ack);
                } else {
                    // Default ACK
                    byte[] ack = buildIccoaMessage(seq, 2, 0, 7, 0, null);
                    sendAoaFrame(channelId, ack);
                }
            }
        }
    }

    private static void readFully(InputStream in, byte[] b, int off, int len) throws IOException {
        int n = 0;
        while (n < len) {
            int count = in.read(b, off + n, len - n);
            if (count < 0) throw new EOFException("Connection closed by peer");
            n += count;
        }
    }

    // =========================================================================
    // Direct TCP ICCOA 服务 (Auth: 57209, Control: 57219, UIBC: 4321)
    // =========================================================================
    private static void startDirectIccoaServers() {
        // 1. Auth Server on 57209
        pool.execute(() -> {
            try (ServerSocket ss = new ServerSocket(57209)) {
                log("[ICCOA Server] Direct Auth server listening on 57209...");
                while (true) {
                    Socket sock = ss.accept();
                    pool.execute(() -> handleDirectAuth(sock));
                }
            } catch (Exception e) {
                loge("[Direct Auth] " + e.getMessage());
            }
        });

        // 2. Control Server on 57219
        pool.execute(() -> {
            try (ServerSocket ss = new ServerSocket(57219)) {
                log("[ICCOA Server] Direct Control server listening on 57219...");
                while (true) {
                    Socket sock = ss.accept();
                    pool.execute(() -> handleDirectControl(sock));
                }
            } catch (Exception e) {
                loge("[Direct Control] " + e.getMessage());
            }
        });

        // 3. UIBC Server on 4321: 在 USB AOA 模式下由 CarLink 本地代理 (LocalServerSocketReadThread) 监听，
        // BridgeServer 严禁监听 4321，否则会导致 CarLink 抛出 EADDRINUSE 并断开车联！
        // 触控数据由 BridgeServer 作为客户端连接 127.0.0.1:4321 或通过 aoa.sendUibcEvent 直接送达。
    }

    private static void handleDirectAuth(Socket sock) {
        try (InputStream in = sock.getInputStream(); OutputStream out = sock.getOutputStream()) {
            byte[] hdr = new byte[20];
            while (true) {
                readFully(in, hdr, 0, 20);
                int totalLen = ((hdr[0] & 0xFF) << 24) | ((hdr[1] & 0xFF) << 16) |
                               ((hdr[2] & 0xFF) << 8) | (hdr[3] & 0xFF);
                int seq = ((hdr[4] & 0xFF) << 24) | ((hdr[5] & 0xFF) << 16) |
                          ((hdr[6] & 0xFF) << 8) | (hdr[7] & 0xFF);
                int bodyLen = totalLen - 20;
                if (bodyLen > 0) {
                    byte[] body = new byte[bodyLen];
                    readFully(in, body, 0, bodyLen);
                }

                byte[] respPb = buildAuthResponse();
                byte[] respMsg = buildIccoaMessage(seq, 2, 1, 3, 2, respPb);
                out.write(respMsg);
                out.flush();
                setCarwithConnected(true);
                log("[Direct Auth] Responded with AuthResponse(SUCCESS)");
            }
        } catch (Exception ignored) {}
    }

    private static void handleDirectControl(Socket sock) {
        try (InputStream in = sock.getInputStream(); OutputStream out = sock.getOutputStream()) {
            byte[] hdr = new byte[20];
            while (true) {
                readFully(in, hdr, 0, 20);
                int totalLen = ((hdr[0] & 0xFF) << 24) | ((hdr[1] & 0xFF) << 16) |
                               ((hdr[2] & 0xFF) << 8) | (hdr[3] & 0xFF);
                int seq = ((hdr[4] & 0xFF) << 24) | ((hdr[5] & 0xFF) << 16) |
                          ((hdr[6] & 0xFF) << 8) | (hdr[7] & 0xFF);
                int cmdId = ((hdr[14] & 0xFF) << 8) | (hdr[15] & 0xFF);
                int bodyLen = totalLen - 20;
                if (bodyLen > 0) {
                    byte[] body = new byte[bodyLen];
                    readFully(in, body, 0, bodyLen);
                }

                if (cmdId == 24) {
                    byte[] cfgPb = buildGetUCarConfigResponse();
                    byte[] respMsg = buildIccoaMessage(seq, 2, 1, 1, 25, cfgPb);
                    out.write(respMsg);
                    out.flush();
                    setCarwithConnected(true);
                    log("[Direct Control] Responded to GetUCarConfigRequest");
                } else {
                    byte[] ack = buildIccoaMessage(seq, 2, 0, 7, 0, null);
                    out.write(ack);
                    out.flush();
                }
            }
        } catch (Exception ignored) {
        } finally {
            setCarwithConnected(false);
        }
    }

    // =========================================================================
    // TouchDaemon Client (Disabled - Replaced with zero-latency native a2 & direct input)
    // =========================================================================
    public static class TouchClient {
        public static boolean send(String cmd) {
            return false;
        }
        public static void close() {}
    }

    // =========================================================================
    // UIBC 双向触控与按键分发 (原生 a2.M + Linux 硬件层 input -d 双轨极速分发)
    // =========================================================================
    private static volatile long sLastDownTime = 0;

    public 
    /** 用 carlink 原生 a2.M 注入完整 MotionEvent（保持 downTime，兼容卡片 App） */
    /** 稳定基线：只注入推流来源/桌面屏，坐标按画面实际尺寸线性映射 */
    static volatile int sHomeDispId = -1, sHomeW = 1920, sHomeH = 1080;
    static volatile float sDockWidthPx = 0f;
    static volatile int sStreamW = 1920, sStreamH = 1080;
    static volatile int sGestureDispId = -1;

    static void beginGesture(int fallbackDispId, float srcW, float srcH) {
        if (srcW > 10) sStreamW = (int) srcW;
        if (srcH > 10) sStreamH = (int) srcH;
        int id = sCaptureDispId;
        if (id <= 0) id = fallbackDispId;
        if (id <= 0) id = 1;
        sGestureDispId = id;
        sHomeDispId = id;
        try {
            if (sContext != null) {
                android.hardware.display.DisplayManager dm =
                        (android.hardware.display.DisplayManager) sContext.getSystemService(Context.DISPLAY_SERVICE);
                if (dm != null) {
                    android.view.Display d = dm.getDisplay(id);
                    if (d != null) {
                        sHomeW = d.getWidth();
                        sHomeH = d.getHeight();
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (sHomeW <= 0) sHomeW = sStreamW;
        if (sHomeH <= 0) sHomeH = sStreamH;
        log("[Touch] stable disp=" + sGestureDispId + " " + sHomeW + "x" + sHomeH + " src=" + sStreamW + "x" + sStreamH);
    }

    static volatile int sAppDispId = -1, sAppW = 0, sAppH = 0;

    static void refreshAppDisplay() {
        try {
            if (sContext == null) return;
            android.hardware.display.DisplayManager dm =
                    (android.hardware.display.DisplayManager) sContext.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) return;
            int id = -1, w = 0, h = 0;
            for (android.view.Display d : dm.getDisplays()) {
                if (d == null) continue;
                int did = d.getDisplayId();
                if (did == 0 || did == 1) continue;
                String name = d.getName() != null ? d.getName() : "";
                if (!name.contains("carlink") && !name.contains("CarWith") && !name.contains("miui.carlink")) continue;
                int dw = d.getWidth(), dh = d.getHeight();
                if (dw <= 0 || dh <= 0) continue;
                if (dw == 1920 && dh == 1080) continue; // 跳过桌面
                if (id < 0 || dw * dh > w * h) { id = did; w = dw; h = dh; }
            }
            sAppDispId = id;
            sAppW = w;
            sAppH = h;
        } catch (Throwable ignored) {}
    }


    /** 动态测量左侧 DOCKER 宽度：解析三方应用窗口在桌面上的 left 边 */
    static float measureDockWidth() {
        try {
            String out = com.tesla.carwith.RootController.execSu(
                    "dumpsys window windows 2>/dev/null | grep -E 'mFrame|packageName=|com.tencent.mm|com.ss.android' | head -60");
            if (out == null || out.isEmpty()) return sDockWidthPx;
            // 找 app 包的 mFrame=[L,T][R,B]
            java.util.regex.Matcher fr = java.util.regex.Pattern
                    .compile("mFrame=\\[([0-9]+),([0-9]+)\\]\\[([0-9]+),([0-9]+)\\]").matcher(out);
            int bestL = -1, bestR = -1, bestT = -1, bestB = -1;
            while (fr.find()) {
                int L = Integer.parseInt(fr.group(1));
                int T = Integer.parseInt(fr.group(2));
                int R = Integer.parseInt(fr.group(3));
                int B = Integer.parseInt(fr.group(4));
                // 取面积最大的非全屏窗口（排除状态栏等）
                int area = (R - L) * (B - T);
                if (area > 10000 && area < sStreamW * sStreamH * 2) {
                    if (L > bestL) { // 应用内容区从较大的 left 开始
                        bestL = L; bestR = R; bestT = T; bestB = B;
                    }
                }
            }
            if (bestL > 0 && bestL < sStreamW) {
                sDockWidthPx = bestL;
                log("[Touch] dock width measured=" + sDockWidthPx + " frame=[" + bestL + "," + bestT + "]-[" + bestR + "," + bestB + "]");
            }
        } catch (Throwable ignored) {}
        return sDockWidthPx;
    }

    static float mapGestureX(float x) {
        int sw = Math.max(1, sStreamW);
        int dw = sHomeW > 0 ? sHomeW : sw;
        float v = x * dw / (float) sw;
        return Math.max(0f, Math.min(dw, v));
    }

    static float mapGestureTargetX(float x) {
        if (sGestureTargetApp && sAppW > 0) {
            float dock = appDockWidth();
            float v = (x - dock) * sAppW / Math.max(1f, sStreamW - dock);
            return Math.max(0f, Math.min(sAppW, v));
        }
        return mapGestureX(x);
    }

    static float mapGestureTargetY(float y) {
        if (sGestureTargetApp && sAppH > 0) {
            float v = y * sAppH / (float) Math.max(1, sStreamH);
            return Math.max(0f, Math.min(sAppH, v));
        }
        return mapGestureY(y);
    }

    static float mapGestureY(float y) {
        int sh = Math.max(1, sStreamH);
        int dh = sHomeH > 0 ? sHomeH : sh;
        float v = y * dh / (float) sh;
        return Math.max(0f, Math.min(dh, v));
    }

    /** 只向当前推流来源 display 注入。旧版同时向桌面和 App 虚拟屏双发，导致打开微信后点击位置漂移。 */
    static volatile int sGestureTargetDispId = -1;
    static volatile boolean sGestureTargetApp = false;
    static volatile float sGestureAppDockWidth = 0f;

    private static boolean isAppDisplayShowing() {
        try {
            refreshAppDisplay();
            if (sAppDispId <= 0 || sAppW <= 0 || sAppH <= 0 || sContext == null) return false;
            android.hardware.display.DisplayManager dm =
                    (android.hardware.display.DisplayManager) sContext.getSystemService(Context.DISPLAY_SERVICE);
            android.view.Display d = dm != null ? dm.getDisplay(sAppDispId) : null;
            return d != null && d.getState() == android.view.Display.STATE_ON;
        } catch (Throwable ignored) {}
        return false;
    }

    private static float inferAppDockWidth() {
        float inferred = sStreamW - sStreamH * (sAppW / (float) Math.max(1, sAppH));
        return Math.max(80f, Math.min(sStreamW * 0.25f, inferred));
    }

    private static float appDockWidth() {
        return sGestureAppDockWidth > 0f ? sGestureAppDockWidth : inferAppDockWidth();
    }

    /** 只向当前手势命中的目标屏注入：左侧 Dock 归桌面，右侧应用内容归 AppDisplay。 */
    static void injectToGestureDisplay(int action, float x, float y) {
        if (action == MotionEvent.ACTION_DOWN) {
            boolean appShowing = isAppDisplayShowing();
            float dock = appShowing ? inferAppDockWidth() : 0f;
            sGestureAppDockWidth = dock;
            sGestureTargetApp = appShowing && x >= dock;
            sGestureTargetDispId = sGestureTargetApp && sAppDispId > 0 ? sAppDispId
                    : (sGestureDispId > 0 ? sGestureDispId : (sCaptureDispId > 0 ? sCaptureDispId : 1));
        }
        int id = sGestureTargetDispId > 0 ? sGestureTargetDispId
                : (sGestureDispId > 0 ? sGestureDispId : (sCaptureDispId > 0 ? sCaptureDispId : 1));
        float ax, ay;
        if (sGestureTargetApp && sAppDispId > 0 && sAppW > 0 && sAppH > 0) {
            float dock = appDockWidth();
            float srcW = Math.max(1f, sStreamW - dock);
            ax = (x - dock) * sAppW / srcW;
            ay = y * sAppH / (float) Math.max(1, sStreamH);
            ax = Math.max(0f, Math.min(sAppW, ax));
            ay = Math.max(0f, Math.min(sAppH, ay));
        } else {
            ax = mapGestureX(x);
            ay = mapGestureY(y);
        }
        sendGesture("DID " + id);
        if (action == MotionEvent.ACTION_DOWN) {
            sendGesture("DOWN " + Math.round(ax) + " " + Math.round(ay));
        } else if (action == MotionEvent.ACTION_MOVE) {
            sendGesture("MOVE " + Math.round(ax) + " " + Math.round(ay));
        } else if (action == MotionEvent.ACTION_UP) {
            sendGesture("UP " + Math.round(ax) + " " + Math.round(ay));
        }
    }

    static boolean injectViaA2(int action, float x, float y, int dispId, boolean isTap) {
        if (!ensureNativeA2Initialized()) return false;
        if (sNativeA2Instance == null || sNativeA2InjectMethod == null) return false;
        try {
            long now = SystemClock.uptimeMillis();
            if (action == MotionEvent.ACTION_DOWN || (action == MotionEvent.ACTION_MOVE && sLastDownTime == 0)) {
                sLastDownTime = now;
            }
            long downTime = (sLastDownTime > 0) ? sLastDownTime : now;
            MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
            props[0] = new MotionEvent.PointerProperties();
            props[0].id = 0;
            props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
            MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
            coords[0] = new MotionEvent.PointerCoords();
            coords[0].x = x;
            coords[0].y = y;
            coords[0].pressure = (action == MotionEvent.ACTION_UP) ? 0.0f : 1.0f;
            coords[0].size = 1.0f;
            MotionEvent ev = MotionEvent.obtain(downTime, now, action, 1, props, coords, 0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
            try {
                Method sd = MotionEvent.class.getMethod("setDisplayId", int.class);
                sd.invoke(ev, dispId);
            } catch (Throwable ignored) {}
            Object res = sNativeA2InjectMethod.invoke(sNativeA2Instance, ev, 0, dispId);
            boolean ok = !(res instanceof Boolean) || (Boolean) res;
            if (action == MotionEvent.ACTION_UP) {
                sLastDownTime = 0;
            }
            log("[Touch] a2.M act=" + action + " (" + (int)x + "," + (int)y + ") disp=" + dispId + " -> " + res);
            return ok;
        } catch (Throwable t) {
            log("[-] a2.M failed: " + t.getMessage());
            return false;
        }
    }

    static boolean injectNativeMotionEvent(int action, float x, float y, int dispId) {
        boolean a2ok = ensureNativeA2Initialized();
        if (!a2ok) {
            try {
                Object im = null;
                try {
                    im = android.hardware.input.InputManager.class.getMethod("getInstance").invoke(null);
                } catch (Throwable ignored) {}
                if (im == null && sContext != null) {
                    try { im = sContext.getSystemService("input"); } catch (Throwable ignored) {}
                }
                if (im != null) {
                    long now = SystemClock.uptimeMillis();
                    if (action == MotionEvent.ACTION_DOWN) sLastDownTime = now;
                    long downTime = (sLastDownTime > 0) ? sLastDownTime : now;
                    MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
                    props[0] = new MotionEvent.PointerProperties();
                    props[0].id = 0;
                    props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
                    MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
                    coords[0] = new MotionEvent.PointerCoords();
                    coords[0].x = x;
                    coords[0].y = y;
                    coords[0].pressure = (action == MotionEvent.ACTION_UP) ? 0.0f : 1.0f;
                    coords[0].size = 1.0f;
                    MotionEvent ev = MotionEvent.obtain(downTime, now, action, 1, props, coords, 0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
                    try { MotionEvent.class.getMethod("setDisplayId", int.class).invoke(ev, dispId); } catch (Throwable ignored) {}
                    Method inj = null;
                    for (Method m : im.getClass().getMethods()) {
                        if ("injectInputEvent".equals(m.getName()) && m.getParameterCount() >= 2
                                && InputEvent.class.isAssignableFrom(m.getParameterTypes()[0])) {
                            inj = m; break;
                        }
                    }
                    if (inj != null) {
                        inj.setAccessible(true);
                        Object res = (inj.getParameterCount() == 2)
                                ? inj.invoke(im, ev, 0)
                                : inj.invoke(im, ev, 0, 0);
                        log("[Touch] InputManager.inject disp=" + dispId + " -> " + res);
                        if (res instanceof Boolean && (Boolean) res) return true;
                    }
                }
            } catch (Throwable t) {
                log("[-] InputManager inject failed: " + t);
            }
        }
        if (sNativeA2Instance != null && sNativeA2InjectMethod != null) {
            try {
                long now = SystemClock.uptimeMillis();
                if (action == MotionEvent.ACTION_DOWN) {
                    sLastDownTime = now;
                }
                long downTime = (sLastDownTime > 0) ? sLastDownTime : now;

                MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
                props[0] = new MotionEvent.PointerProperties();
                props[0].id = 0;
                props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;

                MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
                coords[0] = new MotionEvent.PointerCoords();
                coords[0].x = x;
                coords[0].y = y;
                coords[0].pressure = (action == MotionEvent.ACTION_UP) ? 0.0f : 1.0f;
                coords[0].size = 1.0f;

                MotionEvent ev = MotionEvent.obtain(
                    downTime,
                    now,
                    action,
                    1,
                    props,
                    coords,
                    0,
                    0,
                    1.0f,
                    1.0f,
                    0,
                    0,
                    InputDevice.SOURCE_TOUCHSCREEN,
                    0
                );
                try {
                    Method setDisplayIdMethod = MotionEvent.class.getMethod("setDisplayId", int.class);
                    setDisplayIdMethod.invoke(ev, dispId);
                } catch (Throwable ignored) {}

                Object res = sNativeA2InjectMethod.invoke(sNativeA2Instance, ev, 0, dispId);
                return Boolean.TRUE.equals(res);
            } catch (Throwable t) {
                loge("injectNativeMotionEvent error: " + t.getMessage());
            }
        }
        return false;
    }

    public static boolean injectNativeMultiMotionEvent(int action, float x0, float y0, float x1, float y1, int dispId) {
        boolean a2ok = ensureNativeA2Initialized();
        if (!a2ok) log("[Touch] a2 not ready, will fallback");
        if (sNativeA2Instance != null && sNativeA2InjectMethod != null) {
            try {
                long now = SystemClock.uptimeMillis();
                if (action == MotionEvent.ACTION_DOWN) {
                    action = MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                } else if (action == MotionEvent.ACTION_UP) {
                    action = MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                }
                if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                    sLastDownTime = now;
                }
                long downTime = (sLastDownTime > 0) ? sLastDownTime : now;

                MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[2];
                props[0] = new MotionEvent.PointerProperties();
                props[0].id = 0;
                props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
                props[1] = new MotionEvent.PointerProperties();
                props[1].id = 1;
                props[1].toolType = MotionEvent.TOOL_TYPE_FINGER;

                MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[2];
                coords[0] = new MotionEvent.PointerCoords();
                coords[0].x = x0;
                coords[0].y = y0;
                coords[0].pressure = (action == MotionEvent.ACTION_UP) ? 0.0f : 1.0f;
                coords[0].size = 1.0f;
                coords[1] = new MotionEvent.PointerCoords();
                coords[1].x = x1;
                coords[1].y = y1;
                coords[1].pressure = (action == MotionEvent.ACTION_UP) ? 0.0f : 1.0f;
                coords[1].size = 1.0f;

                MotionEvent ev = MotionEvent.obtain(
                    downTime,
                    now,
                    action,
                    2,
                    props,
                    coords,
                    0,
                    0,
                    1.0f,
                    1.0f,
                    0,
                    0,
                    InputDevice.SOURCE_TOUCHSCREEN,
                    0
                );
                try {
                    Method setDisplayIdMethod = MotionEvent.class.getMethod("setDisplayId", int.class);
                    setDisplayIdMethod.invoke(ev, dispId);
                } catch (Throwable ignored) {}

                Object res = sNativeA2InjectMethod.invoke(sNativeA2Instance, ev, 0, dispId);
                return Boolean.TRUE.equals(res);
            } catch (Throwable t) {
                loge("injectNativeMultiMotionEvent error: " + t.getMessage());
            }
        }
        return false;
    }

    public static void injectTap(int x, int y, int width, int height) {
        pool.execute(() -> {
            injectTouch(MotionEvent.ACTION_DOWN, x, y, width, height, false);
            try { Thread.sleep(28); } catch (Exception ignored) {}
            injectTouch(MotionEvent.ACTION_UP, x, y, width, height, true);
        });
    }

    public static void injectSwipe(int x1, int y1, int x2, int y2, int duration, int width, int height) {
        int targetW = 1920;
        int targetH = 1080;
        String resStr = getResolution();
        if (resStr != null && resStr.contains("x")) {
            String[] parts = resStr.split("x");
            try {
                targetW = Integer.parseInt(parts[0].trim());
                targetH = Integer.parseInt(parts[1].trim());
            } catch (Exception ignored) {}
        }
        final float scaleX = (width > 0 && width != targetW) ? ((float) targetW / (float) width) : 1.0f;
        final float scaleY = (height > 0 && height != targetH) ? ((float) targetH / (float) height) : 1.0f;
        final float mx1 = (float) x1 * scaleX;
        final float my1 = (float) y1 * scaleY;
        final float mx2 = (float) x2 * scaleX;
        final float my2 = (float) y2 * scaleY;
        final int dispId = getActiveDisplayIdInt();
        duration = Math.max(80, Math.min(1000, duration));
        final int dur = duration;

        pool.execute(() -> {
            try {
                injectNativeMotionEvent(MotionEvent.ACTION_DOWN, mx1, my1, dispId);
                int steps = Math.max(5, dur / 25);
                for (int i = 1; i <= steps; i++) {
                    float cx = mx1 + (mx2 - mx1) * i / steps;
                    float cy = my1 + (my2 - my1) * i / steps;
                    injectNativeMotionEvent(MotionEvent.ACTION_MOVE, cx, cy, dispId);
                    try { Thread.sleep(dur / steps); } catch (Exception ignored) {}
                }
                injectNativeMotionEvent(MotionEvent.ACTION_UP, mx2, my2, dispId);
            } catch (Throwable ignored) {}
        });
    }

    public static void injectZoom(String dir, int x, int y) {
        final int dispId = getActiveDisplayIdInt();
        final boolean isIn = "in".equalsIgnoreCase(dir);
        pool.execute(() -> {
            // 只发送一组真实双指事件。旧版同时点地图 +/-、点屏幕并再次注入 Pinch，导致地图抖动/不跟手。
            float startSpan = isIn ? 70.0f : 230.0f;
            float endSpan = isIn ? 230.0f : 70.0f;
            int steps = 8;
            long downTime = SystemClock.uptimeMillis();
            try {
                injectNativeMultiMotionEvent(MotionEvent.ACTION_DOWN, x - startSpan, y, x + startSpan, y, dispId);
                for (int i = 1; i <= steps; i++) {
                    float t = i / (float) steps;
                    float curSpan = startSpan + (endSpan - startSpan) * t;
                    injectNativeMultiMotionEvent(MotionEvent.ACTION_MOVE, x - curSpan, y, x + curSpan, y, dispId);
                    Thread.sleep(16);
                }
                injectNativeMultiMotionEvent(MotionEvent.ACTION_UP, x - endSpan, y, x + endSpan, y, dispId);
            } catch (Throwable ignored) {}
        });
    }

    public static void injectDismissDialog() {
        final int dispId = getActiveDisplayIdInt();

        pool.execute(() -> {
            execCmd("input -d " + dispId + " tap 1340 550"); // 投屏应用不支持跳转 [知道了]
            try { Thread.sleep(80); } catch (Exception ignored) {}
            execCmd("input -d " + dispId + " tap 1095 455"); // 桌面新布局 [立即体验]
            try { Thread.sleep(80); } catch (Exception ignored) {}
            execCmd("input -d " + dispId + " tap 825 455");  // 桌面新布局 [取消]
            try { Thread.sleep(80); } catch (Exception ignored) {}
            execCmd("input -d " + dispId + " tap 960 550");  // 通用确定/关闭
        });
    }

    public static void injectTouch(int action, int x, int y, int width, int height) {
        injectTouch(action, x, y, width, height, false);
    }

    public static void injectTouch(int action, int x, int y, int width, int height, boolean isTap) {
        // 坐标空间 = 客户端推流画面 (width x height)，完全不依赖配置分辨率
        final float mx = (float) x;
        final float my = (float) y;
        final int dispId = getActiveDisplayIdInt();

        // 动态：按推流来源屏 + 客户端实际画面尺寸做线性映射
        if (action == MotionEvent.ACTION_DOWN) {
            beginGesture(dispId, width, height);
        }
        if (sGestureDispId <= 0) beginGesture(dispId, width, height);

        boolean injected = false;
        // 1) 按目标屏注入（TouchInject 保持 downTime）
        try {
            injectToGestureDisplay(action, mx, my);
            injected = true;
        } catch (Throwable t) {
            log("[-] gesture display inject: " + t.getMessage());
        }
        // 2) UIBC 兜底（原生路由）
        if (!injected) {
            try {
                if (sNativeUibcInstance != null && sNativeUibcTouchMethod != null) {
                    sNativeUibcTouchMethod.invoke(sNativeUibcInstance, mx, my, action);
                    injected = true;
                }
            } catch (Throwable ignored) {}
        }
        if (!injected) {
            try {
                int ax = Math.round(mx), ay = Math.round(my);
                long nowMs = System.currentTimeMillis();
                // 优先真 MotionEvent 流（TouchInject，保留 downTime，支持拖动/双指）
                sendGesture("DID " + dispId);
                if (action == MotionEvent.ACTION_DOWN) {
                    sStartX = ax; sStartY = ay;
                    sLastMoveX = ax; sLastMoveY = ay;
                    sDownAtMs = nowMs;
                    sendGesture("DOWN " + ax + " " + ay);
                    if (isTap) {
                        sendGesture("UP " + ax + " " + ay);
                        sDownAtMs = 0;
                        sTapConsumed = true;
                    } else {
                        sTapConsumed = false;
                    }
                    injected = true;
                } else if (action == MotionEvent.ACTION_MOVE && sDownAtMs > 0) {
                    // 每个 MOVE 都下发：丢点会造成台阶感抖动；平滑交给 TouchInject 自适应补点
                    if (ax != sLastMoveX || ay != sLastMoveY) {
                        sendGesture("MOVE " + ax + " " + ay);
                        sLastMoveX = ax; sLastMoveY = ay;
                    }
                    injected = true;
                } else if (action == MotionEvent.ACTION_UP) {
                    if (sDownAtMs > 0) {
                        sendGesture("UP " + sLastMoveX + " " + sLastMoveY);
                        sDownAtMs = 0;
                    } else if (sTapConsumed) {
                        sTapConsumed = false; // 已在 DOWN 时点完，忽略
                    } else {
                        sendGesture("TAP " + ax + " " + ay);
                    }
                    injected = true;
                } else {
                    sendGesture("TAP " + ax + " " + ay);
                    injected = true;
                }
                injected = true;
            } catch (Throwable t) {
                log("[-] gesture inject failed: " + t.getMessage());
            }
        }

        if (!injected && sNativeUibcInstance != null && sNativeUibcTouchMethod != null) {
            try {
                sNativeUibcTouchMethod.invoke(sNativeUibcInstance, mx, my, action);
                injected = true;
            } catch (Throwable ignored) {}
        }
    }

    public static void injectMultiTouch(int action, int x0, int y0, int x1, int y1, int width, int height) {
        int dispId = sGestureDispId > 0 ? sGestureDispId : (sCaptureDispId > 0 ? sCaptureDispId : getActiveDisplayIdInt());
        if (action == MotionEvent.ACTION_DOWN) {
            beginGesture(dispId, width, height);
            dispId = sGestureDispId;
        }
        int ax0 = Math.round(mapGestureTargetX(x0));
        int ay0 = Math.round(mapGestureTargetY(y0));
        int ax1 = Math.round(mapGestureTargetX(x1));
        int ay1 = Math.round(mapGestureTargetY(y1));
        try {
            sendGesture("DID " + dispId);
            if (action == 0) {
                sendGesture("P2DOWN " + ax0 + " " + ay0 + " " + ax1 + " " + ay1);
            } else if (action == 2) {
                sendGesture("P2MOVE " + ax0 + " " + ay0 + " " + ax1 + " " + ay1);
            } else {
                sendGesture("P2UP " + ax0 + " " + ay0);
            }
        } catch (Throwable t) {
            log("[-] multi: " + t.getMessage());
        }
    }

    public static void injectKey(int action, int keycode) {
        int dispId = getActiveDisplayIdInt();
        long now = android.os.SystemClock.uptimeMillis();
        KeyEvent ev = new KeyEvent(now, now, action, keycode, 0);

        if (sNativeA2Instance != null && sNativeA2InjectMethod != null) {
            pool.execute(() -> {
                try {
                    Object res = sNativeA2InjectMethod.invoke(sNativeA2Instance, ev, 0, dispId);
                    log("[BridgeServer] Native a2 injectKey (code=" + keycode + ", action=" + action + ", disp=" + dispId + ") -> " + res);
                } catch (Throwable t) {
                    loge("Native a2 key error: " + t.getMessage());
                }
            });
            return;
        }

        if (sNativeUibcInstance != null && sNativeUibcKeyMethod != null) {
            pool.execute(() -> {
                try {
                    sNativeUibcKeyMethod.invoke(sNativeUibcInstance, ev);
                } catch (Throwable t) {
                    loge("Native UIBC key error: " + t.getMessage());
                }
            });
            return;
        }

        // Action: 0 = DOWN, 1 = UP
        String json = "{\"type\":2,\"action\":" + action + ",\"keycode\":" + keycode + ",\"metaState\":0}";
        AoaClientHandler aoa = activeAoaClient;
        if (aoa != null) {
            aoa.sendUibcEvent(json);
        }
        synchronized (uibcLock) {
            if (directUibcOut != null) {
                try {
                    directUibcOut.write((json + "\n").getBytes(StandardCharsets.UTF_8));
                    directUibcOut.flush();
                } catch (Exception ignored) {}
            }
        }
        pool.execute(() -> execCmd("input -d " + dispId + " keyevent " + keycode));
    }

    private static void ensureCarlinkUibcConnected() {
        if (directUibcOut != null) return;
        try {
            Socket s = new Socket("127.0.0.1", 4321);
            s.setTcpNoDelay(true);
            directUibcSocket = s;
            directUibcOut = s.getOutputStream();
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // 独立虚拟大屏自适应检测与画面捕获引擎
    // =========================================================================
    private static String findSfDisplayId() {
        // Display 重建后 SF ID 会变化，必须优先查询当前系统，旧缓存只能在验证存在后使用。
        try {
            String dump = execCmd("dumpsys SurfaceFlinger --display-id");
            if (dump != null && !dump.isEmpty()) {
                for (String l : dump.split("\n")) {
                    l = l.trim();
                    if (l.contains("com.miui.carlink") || l.contains("CarLink") || l.contains("CarWith") ||
                        (l.contains("Virtual display") && !l.contains("minimap"))) {
                        String[] parts = l.split("\\s+");
                        if (parts.length >= 2 && parts[0].equalsIgnoreCase("Display")) {
                            String id = parts[1];
                            if (id.matches("\\d+")) {
                                return id;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            File fSf = new File("/data/local/tmp/tesla_sf_display_id");
            if (fSf.exists()) {
                try (BufferedReader r = new BufferedReader(new FileReader(fSf))) {
                    String line = r.readLine();
                    if (line != null && line.trim().matches("\\d+") && !line.trim().equals("0")) {
                        return line.trim();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static String findLogicalDisplayId() {
        if (sContext != null) {
            try {
                android.hardware.display.DisplayManager dm = (android.hardware.display.DisplayManager) sContext.getSystemService(Context.DISPLAY_SERVICE);
                if (dm != null) {
                    for (android.view.Display d : dm.getDisplays()) {
                        String name = d.getName();
                        if (name != null && (name.contains("com.miui.carlink") || name.contains("carlink") || name.contains("CarWith"))) {
                            Point size = new Point();
                            d.getRealSize(size);
                            if (size.x == 1920 && size.y == 1080) {
                                return String.valueOf(d.getDisplayId());
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        try {
            File fSf = new File("/data/local/tmp/tesla_logical_display_id");
            if (fSf.exists()) {
                try (BufferedReader r = new BufferedReader(new FileReader(fSf))) {
                    String line = r.readLine();
                    if (line != null && !line.trim().isEmpty() && !line.trim().equals("0")) {
                        return line.trim();
                    }
                }
            }
        } catch (Throwable ignored) {}

        try {
            String winDump = execCmd("dumpsys window windows");
            if (winDump != null && !winDump.isEmpty()) {
                // 首选 HomeActivity 所在的 Display ID（主车机 UI 与弹窗的核心屏幕）
                java.util.regex.Matcher mHome = java.util.regex.Pattern.compile("HomeActivity[^\\n]*\\n\\s*mDisplayId=(\\d+)").matcher(winDump);
                if (mHome.find()) {
                    return mHome.group(1);
                }
                java.util.regex.Matcher mw = java.util.regex.Pattern.compile("Window #\\d+ Window\\{[^}]+com\\.miui\\.carlink[\\s\\S]*?mDisplayId=(\\d+)").matcher(winDump);
                while (mw.find()) {
                    String dId = mw.group(1);
                    if (dId != null && !"0".equals(dId)) {
                        return dId;
                    }
                }
            }
        } catch (Throwable ignored) {}

        try {
            String dump = execCmd("dumpsys window displays");
            if (dump != null && !dump.isEmpty()) {
                java.util.regex.Matcher mDisp = java.util.regex.Pattern.compile("mDisplayId=(\\d+)[\\s\\S]*?init=1920x1080").matcher(dump);
                if (mDisp.find()) {
                    return mDisp.group(1);
                }
            }
        } catch (Throwable ignored) {}

        return "13"; // 智能兜底默认主车机 Display
    }

    private static byte[] captureInProcess(int displayId) {
        if (Build.VERSION.SDK_INT < 34) {
            return null;
        }
        try {
            Class<?> scCls = Class.forName("android.window.ScreenCapture");
            Class<?> builderCls = Class.forName("android.window.ScreenCapture$ScreenCaptureParams$Builder");
            Constructor<?> builderCtor = builderCls.getConstructor(int.class);
            Object builder = builderCtor.newInstance(displayId);
            Method buildMethod = builderCls.getMethod("build");
            Object params = buildMethod.invoke(builder);

            Method captureMethod = scCls.getMethod("capture",
                    Class.forName("android.window.ScreenCapture$ScreenCaptureParams"),
                    Executor.class,
                    OutcomeReceiver.class);

            final CompletableFuture<byte[]> future = new CompletableFuture<>();
            Executor directExecutor = Runnable::run;

            OutcomeReceiver<Object, Throwable> receiver = new OutcomeReceiver<Object, Throwable>() {
                @Override
                public void onResult(Object result) {
                    try {
                        Method getHbMethod = result.getClass().getMethod("getHardwareBuffer");
                        Method getCsMethod = result.getClass().getMethod("getColorSpace");
                        HardwareBuffer hb = (HardwareBuffer) getHbMethod.invoke(result);
                        ColorSpace cs = (ColorSpace) getCsMethod.invoke(result);
                        if (hb != null) {
                            Bitmap bmp = Bitmap.wrapHardwareBuffer(hb, cs);
                            if (bmp != null) {
                                Bitmap copy = bmp.copy(Bitmap.Config.ARGB_8888, false);
                                hb.close();
                                if (copy != null) {
                                    Bitmap scaled = copy;
                                    int w = copy.getWidth();
                                    int h = copy.getHeight();
                                    if (w > 1920 || h > 1080) {
                                        int tw = 1280;
                                        int th = (int) ((float) h * tw / w);
                                        scaled = Bitmap.createScaledBitmap(copy, tw, th, true);
                                    }
                                    ByteArrayOutputStream baos = new ByteArrayOutputStream(96 * 1024);
                                    scaled.compress(Bitmap.CompressFormat.JPEG, 75, baos);
                                    if (scaled != copy) scaled.recycle();
                                    copy.recycle();
                                    future.complete(baos.toByteArray());
                                    return;
                                }
                            } else {
                                hb.close();
                            }
                        }
                        future.complete(null);
                    } catch (Throwable t) {
                        future.completeExceptionally(t);
                    }
                }

                @Override
                public void onError(Throwable error) {
                    future.completeExceptionally(error);
                }
            };

            captureMethod.invoke(null, params, directExecutor, receiver);
            return future.get(350, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] captureScreenFrame(String sfId, ByteArrayOutputStream byteBuf) {
        if (sfId == null || sfId.isEmpty() || "0".equals(sfId) || "11529215048160651212".equals(sfId)) {
            return null;
        }
        try {
            String targetDisplay = sfId;
            String cmd = "screencap -d " + targetDisplay + " -p";
            ProcessBuilder pb = new ProcessBuilder("sh", "-c", cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();

            byteBuf.reset();
            try (InputStream is = new BufferedInputStream(p.getInputStream(), 32768)) {
                byte[] b = new byte[32768];
                int r;
                while ((r = is.read(b)) != -1) {
                    byteBuf.write(b, 0, r);
                }
            }

            boolean finished = p.waitFor(800, TimeUnit.MILLISECONDS);
            if (!finished) {
                p.destroyForcibly();
                return null;
            }

            byte[] raw = byteBuf.toByteArray();
            if (raw.length > 500 && raw[0] == (byte) 0x89 && raw[1] == 'P' && raw[2] == 'N' && raw[3] == 'G') {
                Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
                if (bmp != null) {
                    Bitmap scaled = bmp;
                    int w = bmp.getWidth();
                    int h = bmp.getHeight();
                    if (w > 1920 || h > 1080) {
                        int tw = 1280;
                        int th = (int) ((float) h * tw / w);
                        scaled = Bitmap.createScaledBitmap(bmp, tw, th, true);
                    }
                    ByteArrayOutputStream baos = new ByteArrayOutputStream(96 * 1024);
                    scaled.compress(Bitmap.CompressFormat.JPEG, 75, baos);
                    if (scaled != bmp) scaled.recycle();
                    bmp.recycle();
                    return baos.toByteArray();
                }
                return raw;
            }
        } catch (Throwable t) {
            loge("[ScreenCapture] Error: " + t.getMessage());
        }
        return null;
    }

    private static void runScreenCaptureLoop() {
        log("[ScreenCapture] Engine started.");
        long lastCheck = 0;
        ByteArrayOutputStream byteBuf = new ByteArrayOutputStream(512 * 1024);

        while (sRunning) {
            try {
                if (activeStreamClients.get() <= 0 && wsStreamClients.isEmpty()) {
                    Thread.sleep(200);
                    continue;
                }

                long now = System.currentTimeMillis();
                if (now - lastCheck > 3000) {
                    activeSfDisplayId = findSfDisplayId();
                    String logical = findLogicalDisplayId();
                    // 只允许合法的小整数 display id，禁止把 SF 层号当成 display id（会导致触控打错屏）
                    if (logical != null && logical.matches("\\d{1,5}")) {
                        activeLogicalDisplayId = logical;
                        activeDisplayId = logical;
                    }
                    lastCheck = now;
                }

                // 如果已经有来自 HookEntry 的真实图像流 (不是待命占位帧)，不需要运行 screencap
                boolean hasLiveStream = false;
                synchronized (frameLock) {
                    if (latestJpegFrame != null && latestJpegFrame != sStandbyFrame) {
                        hasLiveStream = true;
                    }
                }
                if (hasLiveStream) {
                    Thread.sleep(100);
                    continue;
                }

                // 没有检测到有效虚拟副屏时，休眠 400ms，绝不盲目 fork screencap 进程
                if (activeSfDisplayId == null || activeSfDisplayId.isEmpty() || "0".equals(activeSfDisplayId) || "11529215048160651212".equals(activeSfDisplayId)) {
                    Thread.sleep(400);
                    continue;
                }

                byte[] frame = null;
                try {
                    String logical = activeLogicalDisplayId != null ? activeLogicalDisplayId : findLogicalDisplayId();
                    if (logical != null && logical.matches("\\d{1,5}")) {
                        frame = captureInProcess(Integer.parseInt(logical));
                    }
                } catch (Throwable ignored) {}
                if (frame == null) frame = captureScreenFrame(activeSfDisplayId, byteBuf);
                if (frame != null && frame.length > 500) {
                    synchronized (frameLock) {
                        latestJpegFrame = frame;
                        frameLock.notifyAll();
                    }
                    broadcastWsFrame(frame);
                    Thread.sleep(33);
                } else {
                    Thread.sleep(200);
                }
            } catch (Throwable t) {
                try { Thread.sleep(200); } catch (Exception ignored) {}
            }
        }
    }

    private static void broadcastWsFrame(byte[] frame) {
        if (wsStreamClients.isEmpty()) return;
        for (OutputStream out : wsStreamClients) {
            try {
                sendWsBinaryFrame(out, frame);
            } catch (Exception e) {
                wsStreamClients.remove(out);
            }
        }
    }

    // =========================================================================
    // DNS & LLMNR & mDNS 虚拟局域网解析引擎 (UDP 53, 5354, 5355, 5353)
    // =========================================================================
    private static void startDnsServer() {
        acquireMulticastLock(sContext);

        // 1. 标准 DNS 引擎 (监听 5354 供 iptables PREROUTING 重定向，同时尝试绑定 53)
        pool.execute(() -> runDnsListener(5354));
        pool.execute(() -> runDnsListener(53));

        // 2. LLMNR 链路局域网组播解析 (UDP 5355, 组播 224.0.0.252)
        // 支持局域网内的 Windows、Linux、Chromium 及特斯拉车机浏览器免手动设置秒解 t.carwith.com
        pool.execute(BridgeServer::runLlmnrServer);

        // 3. mDNS 局域网组播解析 (UDP 5353, 组播 224.0.0.251)
        pool.execute(BridgeServer::runMdnsServer);
        // UDP 8089：跨进程 PCM 上报（其它 App 的 AudioTrack 钩子可喂入）
        pool.execute(BridgeServer::runPcmUdpServer);
    }

    private static void runPcmUdpServer() {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket(8089);
            log("[PCM UDP] Listening on UDP 8089 for cross-process audio PCM");
            byte[] buffer = new byte[8192];
            while (sRunning) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                socket.receive(packet);
                if (packet.getLength() > 0) {
                    byte[] chunk = new byte[packet.getLength()];
                    System.arraycopy(packet.getData(), 0, chunk, 0, packet.getLength());
                    feedPcmDataFromTrack(chunk);
                }
            }
        } catch (Exception e) {
            if (sRunning) log("[PCM UDP] " + e.getMessage());
        } finally {
            if (socket != null) try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private static void runDnsListener(int listenPort) {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket(listenPort);
            log("[DNS Engine] Virtual DNS Server listening on UDP " + listenPort + " (t.carwith.com)");
            byte[] buffer = new byte[1024];
            while (sRunning) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                socket.receive(packet);
                handleDnsQuery(socket, packet, false);
            }
        } catch (Exception e) {
            if (sRunning && listenPort == 5354) {
                loge("[DNS Engine] Failed on port " + listenPort + ": " + e.getMessage());
            }
        } finally {
            if (socket != null) try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private static void runLlmnrServer() {
        MulticastSocket socket = null;
        try {
            socket = new MulticastSocket(5355);
            InetAddress group = InetAddress.getByName("224.0.0.252");
            try {
                socket.joinGroup(group);
            } catch (Throwable ignored) {}
            try {
                Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                if (ifaces != null) {
                    for (NetworkInterface nif : Collections.list(ifaces)) {
                        try {
                            if (nif.isUp() && nif.supportsMulticast() && !nif.isLoopback()) {
                                socket.joinGroup(new InetSocketAddress(group, 5355), nif);
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable ignored) {}
            log("[LLMNR Engine] LLMNR Server listening on 224.0.0.252:5355 (t.carwith.com)");
            byte[] buffer = new byte[1024];
            while (sRunning) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                socket.receive(packet);
                handleDnsQuery(socket, packet, true);
            }
        } catch (Exception e) {
            if (sRunning) log("[LLMNR Engine] Standby: " + e.getMessage());
        } finally {
            if (socket != null) try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private static void runMdnsServer() {
        MulticastSocket socket = null;
        try {
            socket = new MulticastSocket(5353);
            InetAddress group = InetAddress.getByName("224.0.0.251");
            try {
                socket.joinGroup(group);
            } catch (Throwable ignored) {}
            try {
                Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                if (ifaces != null) {
                    for (NetworkInterface nif : Collections.list(ifaces)) {
                        try {
                            if (nif.isUp() && nif.supportsMulticast() && !nif.isLoopback()) {
                                socket.joinGroup(new InetSocketAddress(group, 5353), nif);
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable ignored) {}
            log("[mDNS Engine] mDNS Server listening on 224.0.0.251:5353 (t.carwith.com)");
            byte[] buffer = new byte[1024];
            while (sRunning) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                socket.receive(packet);
                handleDnsQuery(socket, packet, true);
            }
        } catch (Exception e) {
            if (sRunning) log("[mDNS Engine] Standby: " + e.getMessage());
        } finally {
            if (socket != null) try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private static byte[] parseIpv4Bytes(String ip) {
        if (ip == null || ip.isEmpty() || "127.0.0.1".equals(ip)) return null;
        try {
            String[] parts = ip.split("\\.");
            if (parts.length != 4) return null;
            byte[] b = new byte[4];
            for (int i = 0; i < 4; i++) {
                int val = Integer.parseInt(parts[i]);
                if (val < 0 || val > 255) return null;
                b[i] = (byte) val;
            }
            return b;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean containsIp(List<byte[]> list, byte[] target) {
        if (list == null || target == null) return false;
        for (byte[] b : list) {
            if (Arrays.equals(b, target)) return true;
        }
        return false;
    }

    private static void handleDnsQuery(DatagramSocket socket, DatagramPacket packet, boolean isMulticast) {
        byte[] data = packet.getData();
        int len = packet.getLength();
        if (len < 12) return;

        try {
            int qdCount = ((data[4] & 0xFF) << 8) | (data[5] & 0xFF);
            if (qdCount <= 0) return;

            int idx = 12;
            StringBuilder domain = new StringBuilder();
            while (idx < len && data[idx] != 0) {
                int labelLen = data[idx++] & 0xFF;
                for (int i = 0; i < labelLen && idx < len; i++) {
                    domain.append((char) data[idx++]);
                }
                domain.append('.');
            }
            if (domain.length() > 0) domain.setLength(domain.length() - 1);
            String qName = domain.toString().toLowerCase();

            int qEnd = idx + 5;
            if (qEnd > len) return;

            int qType = ((data[idx + 1] & 0xFF) << 8) | (data[idx + 2] & 0xFF);
            boolean isMatch = qName.contains("carwith") || qName.contains("tespush") || qName.contains("tesla");

            if (isMatch) {
                ByteArrayOutputStream resp = new ByteArrayOutputStream();
                resp.write(data[0]); resp.write(data[1]); // Transaction ID
                int flags = isMulticast ? 0x8400 : 0x8180;
                resp.write((flags >> 8) & 0xFF);
                resp.write(flags & 0xFF);
                resp.write(data[4]); resp.write(data[5]); // Questions

                if (qType == 1) { // Type A (IPv4)
                    List<byte[]> ipList = new ArrayList<>();
                    String wlanIp = getWlanIp();
                    String apIp = getApIp();
                    InetAddress clientAddr = packet.getAddress();
                    String clientHost = (clientAddr != null) ? clientAddr.getHostAddress() : "";
                    // 任意与本机同网段的客户端都视为热点/局域网客户端（兼容 192.168.51.x 等自定义子网）
                    boolean isHotspotClient = isSameSubnetAsAnyLocal(clientHost)
                            || (!apIp.isEmpty() && apIp.contains(".")
                                && clientHost.startsWith(apIp.substring(0, apIp.lastIndexOf('.') + 1)));

                    byte[] targetIp = new byte[]{(byte) 101, (byte) 200, (byte) 208, 6};
                    String localForClient = pickLocalIpForClient(clientHost, wlanIp, apIp);
                    byte[] localBytes = parseIpv4Bytes(localForClient);
                    byte[] apBytes = parseIpv4Bytes(apIp);
                    byte[] lanBytes = parseIpv4Bytes(wlanIp);
                    byte[] lanDnsIp = new byte[]{(byte) 192, (byte) 168, (byte) 3, 115};

                    if (isHotspotClient) {
                        ipList.add(targetIp);
                        if (localBytes != null && !containsIp(ipList, localBytes)) ipList.add(localBytes);
                        if (!containsIp(ipList, lanDnsIp)) ipList.add(lanDnsIp);
                    } else {
                        if (localBytes != null) ipList.add(localBytes);
                        if (lanBytes != null && !containsIp(ipList, lanBytes)) ipList.add(lanBytes);
                        if (apBytes != null && !containsIp(ipList, apBytes)) ipList.add(apBytes);
                        if (!containsIp(ipList, lanDnsIp)) ipList.add(lanDnsIp);
                        if (!containsIp(ipList, targetIp)) ipList.add(targetIp);
                    }
                    resp.write(0x00); resp.write((byte) ipList.size()); // Answer RRs
                    resp.write(0x00); resp.write(0x00);                 // Authority RRs
                    resp.write(0x00); resp.write(0x00);                 // Additional RRs

                    // Copy Question Section
                    resp.write(data, 12, qEnd - 12);

                    for (byte[] ip : ipList) {
                        resp.write(0xC0); resp.write(0x0C);
                        resp.write(0x00); resp.write(0x01); // Type: A
                        resp.write(0x00); resp.write(0x01); // Class: IN
                        resp.write(0x00); resp.write(0x00); resp.write(0x00); resp.write(0x1E); // TTL: 30s
                        resp.write(0x00); resp.write(0x04); // Data length: 4 bytes
                        resp.write(ip);
                    }
                } else {
                    // Type AAAA (IPv6) or other types: return NOERROR with 0 Answer RRs
                    resp.write(0x00); resp.write(0x00); // Answer RRs: 0
                    resp.write(0x00); resp.write(0x00); // Authority RRs
                    resp.write(0x00); resp.write(0x00); // Additional RRs
                    resp.write(data, 12, qEnd - 12);
                }

                byte[] respBytes = resp.toByteArray();
                DatagramPacket replyPacket = new DatagramPacket(respBytes, respBytes.length, packet.getAddress(), packet.getPort());
                socket.send(replyPacket);

                if (isMulticast && packet.getPort() == 5353) {
                    try {
                        InetAddress mDnsGroup = InetAddress.getByName("224.0.0.251");
                        DatagramPacket mcastPacket = new DatagramPacket(respBytes, respBytes.length, mDnsGroup, 5353);
                        socket.send(mcastPacket);
                    } catch (Throwable ignored) {}
                }
            } else if (!isMulticast) {
                // 上游公网 DNS 透明转发：优先请求 Android 本地原生 dnsmasq (127.0.0.1:53)，保证 0 延时且物理级不干扰手机与热点正常上网
                pool.execute(() -> {
                    byte[] fBuf = new byte[1024];
                    try (DatagramSocket localSock = new DatagramSocket()) {
                        // 优先公共 DNS，秒级响应，避免热点车机客户端网络检测超时
                        InetAddress[] dnsChain = new InetAddress[] {
                                InetAddress.getByName("223.5.5.5"),
                                InetAddress.getByName("114.114.114.114"),
                                InetAddress.getByName("127.0.0.1")
                        };
                        DatagramPacket reply = null;
                        for (InetAddress localDns : dnsChain) {
                            try {
                                localSock.setSoTimeout(500);
                                DatagramPacket req = new DatagramPacket(data, len, localDns, 53);
                                localSock.send(req);
                                reply = new DatagramPacket(fBuf, fBuf.length);
                                localSock.receive(reply);
                                if (reply.getLength() > 0) break;
                            } catch (Throwable ignored) {}
                        }
                        if (reply == null || reply.getLength() <= 0) return;
                        boolean resolved = true;
                        DatagramPacket backPacket = new DatagramPacket(reply.getData(), reply.getLength(), packet.getAddress(), packet.getPort());
                        socket.send(backPacket);
                        resolved = true;
                    } catch (Throwable ignored) {}

                    if (false) { // fallback disabled; chain above covers it
                        try (DatagramSocket forwardSock = new DatagramSocket()) {
                            forwardSock.setSoTimeout(1200);
                            InetAddress upstream = InetAddress.getByName("223.5.5.5");
                            DatagramPacket forwardPacket = new DatagramPacket(data, len, upstream, 53);
                            forwardSock.send(forwardPacket);
                            DatagramPacket reply = new DatagramPacket(fBuf, fBuf.length);
                            forwardSock.receive(reply);
                            DatagramPacket backPacket = new DatagramPacket(reply.getData(), reply.getLength(), packet.getAddress(), packet.getPort());
                            socket.send(backPacket);
                        } catch (Throwable ignored) {}
                    }
                });
            }
        } catch (Throwable ignored) {}
    }

    // =========================================================================
    // HTTP & WebSocket Web 服务与 REST API (端口 8080 与 80)
    // =========================================================================
    private static void startHttpServer(int httpPort) {
        pool.execute(() -> {
            ServerSocket ss = null;
            try {
                try {
                    ss = new ServerSocket(httpPort, 100, InetAddress.getByName("0.0.0.0"));
                } catch (Throwable t) {
                    ss = new ServerSocket(httpPort);
                }
                sHttpServerSocket = ss;
                log("[Web Server] Listening on 0.0.0.0:" + httpPort);
                while (sRunning) {
                    Socket sock = ss.accept();
                    sock.setTcpNoDelay(true);
                    pool.execute(() -> handleClient(sock));
                }
            } catch (Exception e) {
                if (sRunning) loge("[Web Server] Failed: " + e.getMessage());
            } finally {
                if (ss != null) try { ss.close(); } catch (Exception ignored) {}
            }
        });

        // 尝试绑定系统标准 80 端口（车机免输入端口号）
        pool.execute(() -> {
            ServerSocket ss80 = null;
            try {
                try {
                    ss80 = new ServerSocket(80, 50, InetAddress.getByName("0.0.0.0"));
                } catch (Throwable t) {
                    ss80 = new ServerSocket(80);
                }
                log("[Web Server] Native HTTP Port 80 bound successfully.");
                while (sRunning) {
                    Socket sock = ss80.accept();
                    sock.setTcpNoDelay(true);
                    pool.execute(() -> handleClient(sock));
                }
            } catch (Exception ignored) {
            } finally {
                if (ss80 != null) try { ss80.close(); } catch (Exception ignored) {}
            }
        });
    }

    private static void handleClient(Socket sock) {
        try {
            try {
                sock.setTcpNoDelay(true);
                sock.setSendBufferSize(256 * 1024);
            } catch (Throwable ignored) {}
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));

            String reqLine = reader.readLine();
            if (reqLine == null || reqLine.isEmpty()) {
                sock.close();
                return;
            }

            String[] parts = reqLine.split("\\s+");
            if (parts.length < 2) {
                sock.close();
                return;
            }

            String method = parts[0].toUpperCase();
            String uri = parts[1];
            if (uri.startsWith("http://") || uri.startsWith("https://")) {
                int schemeEnd = uri.indexOf("://");
                int slash = uri.indexOf('/', schemeEnd + 3);
                if (slash != -1) {
                    uri = uri.substring(slash);
                } else {
                    uri = "/";
                }
            }

            Map<String, String> headers = new HashMap<>();
            String line;
            int contentLength = 0;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) {
                    String k = line.substring(0, c).trim().toLowerCase();
                    String v = line.substring(c + 1).trim();
                    headers.put(k, v);
                    if ("content-length".equals(k)) {
                        try { contentLength = Integer.parseInt(v); } catch (Exception ignored) {}
                    }
                }
            }

            // WebSocket 握手
            if ("websocket".equalsIgnoreCase(headers.get("upgrade"))) {
                handleWebSocketUpgrade(sock, in, out, uri, headers);
                return;
            }

            // 解决 Captive Portal 网络检测（特斯拉车机与手机连入热点时的连通性探测）：
            // 严禁对系统探测返回网页，必须返回 HTTP 204 / Success，杜绝“该网络尝试弹出登录页面”提示
            if (uri.contains("/generate_204") || uri.contains("/gen_204")) {
                out.write("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                return;
            } else if (uri.contains("/hotspot-detect.html")) {
                byte[] b = "<HTML><HEAD><TITLE>Success</TITLE></HEAD><BODY>Success</BODY></HTML>".getBytes(StandardCharsets.UTF_8);
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(b);
                out.flush();
                return;
            } else if (uri.contains("/connecttest.txt") || uri.contains("/ncsi.txt")) {
                byte[] b = "Microsoft Connect Test".getBytes(StandardCharsets.UTF_8);
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(b);
                out.flush();
                return;
            }

            // 处理 REST API 与静态页面
            if (uri.startsWith("/api/status") || uri.startsWith("/cgi-bin/status") || uri.startsWith("/status") || uri.startsWith("/api/info") || uri.startsWith("/cgi-bin/info") || uri.startsWith("/info")) {
                handleApiStatus(out);
            } else if (uri.startsWith("/api/dismiss") || uri.startsWith("/cgi-bin/dismiss") || uri.startsWith("/dismiss")) {
                injectDismissDialog();
                sendJsonResponse(out, "{\"status\":\"ok\",\"message\":\"Dialogs dismissed\"}");
            } else if (uri.startsWith("/api/settings")) {
                if ("POST".equals(method)) {
                    char[] body = new char[contentLength];
                    reader.read(body, 0, contentLength);
                    handleApiSaveSettings(new String(body), out);
                } else {
                    handleApiGetSettings(out);
                }
            } else if (uri.startsWith("/audio.pcm") || uri.startsWith("/api/audio.pcm") || uri.startsWith("/cgi-bin/audio.pcm")) {
                // 必须先于 /api/audio 判断，否则 PCM 流会误入设置接口，网页永远收不到音频。
                handleAudioPcm(sock, out);
            } else if (uri.startsWith("/audio.wav") || uri.startsWith("/api/audio.wav") || uri.startsWith("/cgi-bin/audio.wav")) {
                handleAudioWav(sock, out);
            } else if (uri.startsWith("/api/audio") || uri.startsWith("/cgi-bin/audio")) {
                handleApiAudio(uri, out);
            } else if (uri.startsWith("/api/unblock") || uri.startsWith("/unblock")) {
                unblockHotspot();
                sendJsonResponse(out, "{\"status\":\"ok\"}");
            } else if (uri.startsWith("/api/bt_devices")) {
                handleApiBtDevices(out);
            } else if (uri.startsWith("/api/trigger_connect")) {
                handleApiTriggerConnect(out);
            } else if (uri.startsWith("/api/disconnect")) {
                disconnect();
                sendJsonResponse(out, "{\"status\":\"ok\",\"message\":\"CarWith disconnected\"}");
            } else if (uri.startsWith("/api/touch") || uri.startsWith("/cgi-bin/touch") || uri.startsWith("/touch")) {
                handleApiTouch(uri, out);
            } else if (uri.startsWith("/api/key") || uri.startsWith("/cgi-bin/key") || uri.startsWith("/key")) {
                handleApiKey(uri, out);
            } else if (uri.startsWith("/api/ping") || uri.startsWith("/cgi-bin/ping") || uri.startsWith("/ping")) {
                sendJsonResponse(out, "{\"status\":\"ok\"}");
            } else if (uri.startsWith("/stream") || uri.startsWith("/api/stream") || uri.startsWith("/cgi-bin/stream")) {
                handleMjpegStream(out);
            } else {
                handleStaticFile(uri, headers, out);
            }
        } catch (Throwable ignored) {
        } finally {
            try { sock.close(); } catch (Exception ignored) {}
        }
    }

    private static void handleWebSocketUpgrade(Socket sock, InputStream in, OutputStream out, String uri, Map<String, String> headers) throws IOException {
        String key = headers.get("sec-websocket-key");
        if (key == null) return;

        String accept = getWebSocketAcceptKey(key);
        String resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                      "Upgrade: websocket\r\n" +
                      "Connection: Upgrade\r\n" +
                      "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.UTF_8));
        out.flush();

        if (uri.startsWith("/ws/stream")) {
            wsStreamClients.add(out);
            try {
                // 保持连接，持续读取客户端控制帧或心跳
                while (in.read() != -1) {}
            } finally {
                wsStreamClients.remove(out);
            }
        } else if (uri.startsWith("/ws/touch")) {
            handleWsTouchLoop(in, out);
        }
    }

    private static void handleWsTouchLoop(InputStream in, OutputStream out) {
        try {
            while (true) {
                int b1 = in.read();
                if (b1 == -1) break;
                int b2 = in.read();
                if (b2 == -1) break;

                boolean masked = (b2 & 0x80) != 0;
                int payloadLen = b2 & 0x7F;
                if (payloadLen == 126) {
                    payloadLen = (in.read() << 8) | in.read();
                } else if (payloadLen == 127) {
                    in.skip(8);
                    continue;
                }

                byte[] mask = new byte[4];
                if (masked) {
                    readFully(in, mask, 0, 4);
                }

                byte[] payload = new byte[payloadLen];
                readFully(in, payload, 0, payloadLen);
                if (masked) {
                    for (int i = 0; i < payloadLen; i++) {
                        payload[i] ^= mask[i % 4];
                    }
                }

                // 处理客户端触控 JSON: { "action": 0|1|2|"tap"|"swipe"|"zoom", "x": 100, "y": 200, "w": 1920, "h": 1080, "tap": 1, ... }
                String str = new String(payload, StandardCharsets.UTF_8).trim();
                if (str.startsWith("{") && str.endsWith("}")) {
                    try {
                        org.json.JSONObject obj = new org.json.JSONObject(str);
                        String actionStr = obj.optString("action", "0").trim();
                        int x = obj.optInt("x", 0);
                        int y = obj.optInt("y", 0);
                        int w = obj.optInt("w", 1920);
                        int h = obj.optInt("h", 1080);
                        int count = obj.optInt("count", 1);
                        boolean isTap = obj.optInt("tap", 0) == 1 || obj.optBoolean("tap", false);

                        if ("dismiss".equalsIgnoreCase(actionStr) || "dismiss_dialog".equalsIgnoreCase(actionStr)) {
                            injectDismissDialog();
                        } else if (count >= 2 || obj.has("x1")) {
                            int x0 = obj.optInt("x0", x);
                            int y0 = obj.optInt("y0", y);
                            int x1 = obj.optInt("x1", x);
                            int y1 = obj.optInt("y1", y);
                            int action = 0;
                            try { action = Integer.parseInt(actionStr); } catch (Exception ignored) {}
                            injectMultiTouch(action, x0, y0, x1, y1, w, h);
                        } else if ("tap".equalsIgnoreCase(actionStr)) {
                            injectTap(x, y, w, h);
                        } else if ("swipe".equalsIgnoreCase(actionStr)) {
                            int x2 = obj.optInt("x2", x);
                            int y2 = obj.optInt("y2", y);
                            int dur = obj.optInt("dur", 250);
                            injectSwipe(x, y, x2, y2, dur, w, h);
                        } else if ("zoom".equalsIgnoreCase(actionStr)) {
                            String dir = obj.optString("dir", "in");
                            injectZoom(dir, x, y);
                        } else {
                            int action = 0;
                            try { action = Integer.parseInt(actionStr); } catch (Exception ignored) {}
                            injectTouch(action, x, y, w, h, isTap);
                        }
                    } catch (Throwable t) {
                        loge("WebSocket touch parse error: " + t.getMessage());
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    private static void sendWsBinaryFrame(OutputStream out, byte[] data) throws IOException {
        synchronized (out) {
            out.write(0x82); // FIN + Binary Frame
            if (data.length <= 125) {
                out.write(data.length);
            } else if (data.length <= 65535) {
                out.write(126);
                out.write((data.length >>> 8) & 0xFF);
                out.write(data.length & 0xFF);
            } else {
                out.write(127);
                for (int i = 7; i >= 0; i--) {
                    out.write((int) ((data.length >>> (i * 8)) & 0xFF));
                }
            }
            out.write(data);
            out.flush();
        }
    }

    private static String getWebSocketAcceptKey(String key) {
        try {
            String magic = key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] hash = md.digest(magic.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(hash);
        } catch (Exception e) {
            return "";
        }
    }

    // =========================================================================
    // REST API 处理
    // =========================================================================
    private static void handleApiStatus(OutputStream out) throws IOException {
        String activeIp = getActiveIp();
        String json = "{\n" +
                "  \"version\": \"" + VERSION + "\",\n" +
                "  \"connected\": " + carwithConnected + ",\n" +
                "  \"connection_mode\": \"" + getConnectionMode() + "\",\n" +
                "  \"audio_mode\": \"" + getAudioMode() + "\",\n" +
                "  \"target_bt_mac\": \"" + getTargetBtMac() + "\",\n" +
                "  \"display_id\": \"" + activeDisplayId + "\",\n" +
                "  \"resolution\": \"" + getResolution() + "\",\n" +
                "  \"dpi\": " + getDpi() + ",\n" +
                "  \"quality\": " + getQuality() + ",\n" +
                "  \"ip\": \"" + activeIp + "\",\n" +
                "  \"wlan_ip\": \"" + getWlanIp() + "\",\n" +
                "  \"ap_ip\": \"" + getApIp() + "\",\n" +
                "  \"has_root\": " + isRootGranted() + ",\n" +
                "  \"watchdog_running\": " + sWatchdogStarted + ",\n" +
                "  \"port\": " + port + ",\n" +
                "  \"domain\": \"t.carwith.com\",\n" +
                "  \"tesla_url\": \"http://t.carwith.com\",\n" +
                "  \"tesla_direct_url\": \"http://" + activeIp + ":" + port + "\",\n" +
                "  \"virtual_ip\": \"" + VIRTUAL_PUBLIC_IP + "\"\n" +
                "}";
        sendJsonResponse(out, json);
    }

    private static void handleApiGetSettings(OutputStream out) throws IOException {
        handleApiStatus(out);
    }

    private static void handleApiSaveSettings(String body, OutputStream out) throws IOException {
        try {
            new File(DATA_DIR).mkdirs();
            if (body.contains("\"connection_mode\"")) {
                String mode = extractString(body, "connection_mode", "usb");
                saveConfig("connection_mode", mode);
            }
            if (body.contains("\"audio_mode\"")) {
                String aMode = extractString(body, "audio_mode", "system");
                saveConfig("audio_mode", aMode);
            }
            if (body.contains("\"target_bt_mac\"")) {
                String bt = extractString(body, "target_bt_mac", "");
                saveConfig("target_bt_mac", bt);
            }
            if (body.contains("\"resolution\"")) {
                String res = extractString(body, "resolution", "1920x1080");
                saveConfig("resolution", res);
                try { com.tesla.carwith.virtualizer.HookEntry.onResolutionChanged(res); } catch (Throwable ignored) {}
            }
            if (body.contains("\"dpi\"")) {
                int dpi = extractInt(body, "dpi", 200);
                saveConfig("dpi", String.valueOf(dpi));
            }
            if (body.contains("\"quality\"")) {
                int q = extractInt(body, "quality", 65);
                saveConfig("quality", String.valueOf(q));
            }
            sendJsonResponse(out, "{\"status\":\"ok\",\"message\":\"Settings updated successfully\"}");
        } catch (Exception e) {
            sendJsonResponse(out, "{\"status\":\"error\",\"message\":\"" + e.getMessage() + "\"}");
        }
    }

    private static void handleApiAudio(String uri, OutputStream out) throws IOException {
        Map<String, String> q = parseQuery(uri);
        String mode = q.get("mode");
        if (mode != null && !mode.isEmpty()) {
            saveConfig("audio_mode", mode);
            boolean isWeb = "web".equalsIgnoreCase(mode) || "virtual".equalsIgnoreCase(mode);
            sBsCachedAudioMode = isWeb ? "web" : mode.toLowerCase();
            sBsAudioModeCacheTime = SystemClock.elapsedRealtime();
            if (isWeb) {
                startAudioCapture();
            } else {
                stopAudioCapture();
                sAudioPcmQueue.clear();
            }
            try {
                RootController.execSu("settings put global tesla_audio_mode " + mode +
                        " && echo \"" + mode + "\" > /data/local/tmp/tesla_audio_mode && chmod 666 /data/local/tmp/tesla_audio_mode 2>/dev/null");
            } catch (Throwable ignored) {}
            try {
                if (sContext != null) {
                    Intent it = new Intent("com.tesla.carwith.UPDATE_CONFIG");
                    it.putExtra("audio_mode", mode);
                    it.addFlags(0x01000000 | Intent.FLAG_RECEIVER_FOREGROUND);
                    sContext.sendBroadcast(it);
                }
            } catch (Throwable ignored) {}
            sendJsonResponse(out, "{\"status\":\"ok\",\"mode\":\"" + mode + "\"}");
        } else {
            sendJsonResponse(out, "{\"status\":\"ok\",\"mode\":\"" + getAudioMode() + "\"}");
        }
    }

    private static void handleApiBtDevices(OutputStream out) throws IOException {
        StringBuilder sb = new StringBuilder("{\"devices\":[");
        boolean hasDev = false;
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null) {
                Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                if (bonded != null && !bonded.isEmpty()) {
                    boolean first = true;
                    for (BluetoothDevice dev : bonded) {
                        if (!first) sb.append(",");
                        first = false;
                        String name = dev.getName() != null ? dev.getName().replace("\"", "\\\"") : "Unknown";
                        String addr = dev.getAddress() != null ? dev.getAddress() : "";
                        sb.append("{\"name\":\"").append(name).append("\",\"address\":\"").append(addr).append("\"}");
                    }
                    hasDev = true;
                }
            }
        } catch (Throwable ignored) {}

        if (!hasDev) {
            sb.append("{\"name\":\"Tesla Model Y\",\"address\":\"AA:BB:CC:DD:EE:01\"},");
            sb.append("{\"name\":\"Xiaomi SU7\",\"address\":\"AA:BB:CC:DD:EE:02\"},");
            sb.append("{\"name\":\"车载蓝牙\",\"address\":\"AA:BB:CC:DD:EE:03\"}");
        }
        sb.append("]}");
        sendJsonResponse(out, sb.toString());
    }

    private static void handleApiTriggerConnect(OutputStream out) throws IOException {
        pool.execute(() -> {
            try {
                log("[Trigger] Starting wired CarLink connection...");
                if (sContext != null) {
                    try {
                        android.content.Intent it = new android.content.Intent("com.tesla.carwith.TRIGGER_USB");
                        it.setPackage("com.miui.carlink");
                        sContext.sendBroadcast(it);
                    } catch (Throwable ignored) {}
                }
                try {
                    com.tesla.carwith.virtualizer.HookEntry.triggerWiredConnection(sContext);
                } catch (Throwable ignored) {}
            } catch (Exception ignored) {}
        });
        sendJsonResponse(out, "{\"status\":\"ok\",\"message\":\"CarLink wired connection triggered\"}");
    }

    private static void handleApiTouch(String uri, OutputStream out) throws IOException {
        Map<String, String> q = parseQuery(uri);
        String actionStr = q.getOrDefault("action", "0").trim();
        int x = 0, y = 0, w = 1920, h = 1080;
        try { x = (int) Double.parseDouble(q.getOrDefault("x", "0")); } catch (Exception ignored) {}
        try { y = (int) Double.parseDouble(q.getOrDefault("y", "0")); } catch (Exception ignored) {}
        try {
            String wStr = q.get("w");
            if (wStr == null) wStr = q.get("width");
            if (wStr != null) w = (int) Double.parseDouble(wStr);
        } catch (Exception ignored) {}
        try {
            String hStr = q.get("h");
            if (hStr == null) hStr = q.get("height");
            if (hStr != null) h = (int) Double.parseDouble(hStr);
        } catch (Exception ignored) {}

        int count = 1;
        try { count = Integer.parseInt(q.getOrDefault("count", "1")); } catch (Exception ignored) {}

        if ("dismiss".equalsIgnoreCase(actionStr) || "dismiss_dialog".equalsIgnoreCase(actionStr)) {
            injectDismissDialog();
        } else if (count >= 2 || q.containsKey("x1")) {
            int x0 = x, y0 = y, x1 = x, y1 = y;
            try { x0 = (int) Double.parseDouble(q.getOrDefault("x0", String.valueOf(x))); } catch (Exception ignored) {}
            try { y0 = (int) Double.parseDouble(q.getOrDefault("y0", String.valueOf(y))); } catch (Exception ignored) {}
            try { x1 = (int) Double.parseDouble(q.getOrDefault("x1", String.valueOf(x))); } catch (Exception ignored) {}
            try { y1 = (int) Double.parseDouble(q.getOrDefault("y1", String.valueOf(y))); } catch (Exception ignored) {}
            int action = 0;
            try { action = Integer.parseInt(actionStr); } catch (Exception ignored) {}
            injectMultiTouch(action, x0, y0, x1, y1, w, h);
        } else if ("tap".equalsIgnoreCase(actionStr)) {
            injectTap(x, y, w, h);
        } else if ("swipe".equalsIgnoreCase(actionStr)) {
            int x2 = x, y2 = y, dur = 250;
            try { x2 = (int) Double.parseDouble(q.getOrDefault("x2", String.valueOf(x))); } catch (Exception ignored) {}
            try { y2 = (int) Double.parseDouble(q.getOrDefault("y2", String.valueOf(y))); } catch (Exception ignored) {}
            try { dur = Integer.parseInt(q.getOrDefault("dur", "250")); } catch (Exception ignored) {}
            injectSwipe(x, y, x2, y2, dur, w, h);
        } else if ("zoom".equalsIgnoreCase(actionStr)) {
            String dir = q.getOrDefault("dir", "in");
            injectZoom(dir, x, y);
        } else {
            int action = 0;
            try {
                action = Integer.parseInt(actionStr);
            } catch (Exception e) {
                if ("down".equalsIgnoreCase(actionStr)) action = 0;
                else if ("up".equalsIgnoreCase(actionStr)) action = 1;
                else if ("move".equalsIgnoreCase(actionStr)) action = 2;
            }
            boolean isTap = "1".equals(q.get("tap")) || "true".equalsIgnoreCase(q.get("tap"));
            injectTouch(action, x, y, w, h, isTap);
        }
        sendJsonResponse(out, "{\"status\":\"ok\"}");
    }

    private static void handleApiKey(String uri, OutputStream out) throws IOException {
        Map<String, String> q = parseQuery(uri);
        String actionStr = q.getOrDefault("action", "tap").trim();
        int keycode = 4;
        try { keycode = Integer.parseInt(q.getOrDefault("keycode", "4")); } catch (Exception ignored) {}
        if ("tap".equalsIgnoreCase(actionStr) || "click".equalsIgnoreCase(actionStr)) {
            injectKey(KeyEvent.ACTION_DOWN, keycode);
            try { Thread.sleep(30); } catch (Exception ignored) {}
            injectKey(KeyEvent.ACTION_UP, keycode);
        } else {
            int action = 0;
            try { action = Integer.parseInt(actionStr); } catch (Exception ignored) {}
            injectKey(action, keycode);
        }
        sendJsonResponse(out, "{\"status\":\"ok\"}");
    }

    private static void handleAudioPcm(Socket cl, OutputStream out) {
        final java.util.concurrent.atomic.AtomicBoolean clientAlive = new java.util.concurrent.atomic.AtomicBoolean(true);
        Thread clWatcher = null;
        try {
            try { cl.setTcpNoDelay(true); } catch (Throwable ignored) {}
            try { cl.setSendBufferSize(32768); } catch (Throwable ignored) {}

            out.write(("HTTP/1.1 200 OK\r\n" +
                       "Content-Type: application/octet-stream\r\n" +
                       "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                       "Pragma: no-cache\r\n" +
                       "Connection: close\r\n" +
                       "Access-Control-Allow-Origin: *\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();

            log("[Web Audio] Client connected to /audio.pcm stream");
            sAudioPcmQueue.clear();
            sWebAudioClients++;
            writeWebClientFlag(true);

            // 监听客户端连接关闭 (read 阻塞直到收到 FIN 返回 -1）
            clWatcher = new Thread(() -> {
                try {
                    InputStream in = cl.getInputStream();
                    byte[] b = new byte[64];
                    while (clientAlive.get() && !cl.isClosed()) {
                        int r = in.read(b);
                        if (r == -1) break;
                    }
                } catch (Throwable ignored) {}
                clientAlive.set(false);
                try { cl.close(); } catch (Throwable ignored) {}
            }, "WebAudio-ClWatcher");
            clWatcher.setDaemon(true);
            clWatcher.start();

            long lastKeepAlive = System.currentTimeMillis();
            byte[] keepAliveSilence = new byte[4];

            while (clientAlive.get() && cl != null && !cl.isClosed() && sRunning) {
                byte[] chunk = sAudioPcmQueue.poll(20, TimeUnit.MILLISECONDS);
                if (chunk != null) {
                    out.write(chunk);
                    out.flush();
                    lastKeepAlive = System.currentTimeMillis();
                } else {
                    long now = System.currentTimeMillis();
                    if (now - lastKeepAlive > 1000L) {
                        out.write(keepAliveSilence);
                        out.flush();
                        lastKeepAlive = now;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            clientAlive.set(false);
            try { cl.close(); } catch (Throwable ignored) {}
            if (clWatcher != null) {
                try { clWatcher.interrupt(); } catch (Throwable ignored) {}
            }
            try { if (sWebAudioClients > 0) sWebAudioClients--; } catch (Throwable ignored) {}
            if (sWebAudioClients <= 0) {
                sWebAudioClients = 0;
                writeWebClientFlag(false);
                sAudioPcmQueue.clear();
                stopAudioCapture();
            }
            log("[Web Audio] Client disconnected from /audio.pcm stream (remaining=" + sWebAudioClients + ")");
        }
    }

    private static void handleAudioWav(Socket cl, OutputStream out) {
        try {
            out.write(("HTTP/1.1 200 OK\r\n" +
                       "Content-Type: audio/wav\r\n" +
                       "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                       "Pragma: no-cache\r\n" +
                       "Connection: close\r\n" +
                       "Access-Control-Allow-Origin: *\r\n\r\n").getBytes(StandardCharsets.UTF_8));

            byte[] wavHeader = createWavHeader(44100, 2, 16);
            out.write(wavHeader);
            out.flush();

            startAudioCapture();

            while (cl != null && !cl.isClosed() && sRunning) {
                byte[] chunk = sAudioPcmQueue.poll(20, TimeUnit.MILLISECONDS);
                if (chunk != null) {
                    out.write(chunk);
                    out.flush();
                }
            }
        } catch (Throwable ignored) {}
    }

    private static byte[] createWavHeader(int sampleRate, int channels, int bitsPerSample) {
        byte[] header = new byte[44];
        int byteRate = sampleRate * channels * (bitsPerSample / 8);
        int blockAlign = channels * (bitsPerSample / 8);
        int totalDataLen = 0x7FFFF000;
        int totalLen = totalDataLen + 36;

        header[0] = 'R'; header[1] = 'I'; header[2] = 'F'; header[3] = 'F';
        header[4] = (byte) (totalLen & 0xff);
        header[5] = (byte) ((totalLen >> 8) & 0xff);
        header[6] = (byte) ((totalLen >> 16) & 0xff);
        header[7] = (byte) ((totalLen >> 24) & 0xff);
        header[8] = 'W'; header[9] = 'A'; header[10] = 'V'; header[11] = 'E';
        header[12] = 'f'; header[13] = 'm'; header[14] = 't'; header[15] = ' ';
        header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0;
        header[20] = 1; header[21] = 0; // PCM
        header[22] = (byte) channels; header[23] = 0;
        header[24] = (byte) (sampleRate & 0xff);
        header[25] = (byte) ((sampleRate >> 8) & 0xff);
        header[26] = (byte) ((sampleRate >> 16) & 0xff);
        header[27] = (byte) ((sampleRate >> 24) & 0xff);
        header[28] = (byte) (byteRate & 0xff);
        header[29] = (byte) ((byteRate >> 8) & 0xff);
        header[30] = (byte) ((byteRate >> 16) & 0xff);
        header[31] = (byte) ((byteRate >> 24) & 0xff);
        header[32] = (byte) blockAlign; header[33] = 0;
        header[34] = (byte) bitsPerSample; header[35] = 0;
        header[36] = 'd'; header[37] = 'a'; header[38] = 't'; header[39] = 'a';
        header[40] = (byte) (totalDataLen & 0xff);
        header[41] = (byte) ((totalDataLen >> 8) & 0xff);
        header[42] = (byte) ((totalDataLen >> 16) & 0xff);
        header[43] = (byte) ((totalDataLen >> 24) & 0xff);
        return header;
    }

    private static void handleMjpegStream(OutputStream rawOut) throws IOException {
        BufferedOutputStream out = (rawOut instanceof BufferedOutputStream) ?
                (BufferedOutputStream) rawOut : new BufferedOutputStream(rawOut, 65536);
        activeStreamClients.incrementAndGet();
        synchronized (frameLock) {
            frameLock.notifyAll();
        }
        try {
            out.write(("HTTP/1.1 200 OK\r\n" +
                       "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                       "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                       "Pragma: no-cache\r\n" +
                       "Connection: close\r\n" +
                       "Access-Control-Allow-Origin: *\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();

            // 只要网页开始拉流就立即恢复抓帧；避免 carwithConnected 标志异常时永远显示等待页。
            setCarwithConnected(true);
            pool.execute(() -> {
                try { com.tesla.carwith.virtualizer.HookEntry.startPixelCopyCapture(); } catch (Throwable ignored) {}
            });

            byte[] lastSent = null;
            long lastSentTime = 0;
            while (sRunning) {
                byte[] frame;
                synchronized (frameLock) {
                    if (latestJpegFrame == null) {
                        latestJpegFrame = getStandbyFrame();
                    }
                    if (latestJpegFrame == null || (latestJpegFrame == lastSent && (System.currentTimeMillis() - lastSentTime < 800))) {
                        try { frameLock.wait(100); } catch (Exception ignored) {}
                    }
                    frame = latestJpegFrame != null ? latestJpegFrame : getStandbyFrame();
                }

                long now = System.currentTimeMillis();
                if (frame != null && (frame != lastSent || (now - lastSentTime >= 800)) && frame.length > 0) {
                    String mime = (frame[0] == (byte) 0x89) ? "image/png" : "image/jpeg";
                    out.write(("--frame\r\n" +
                               "Content-Type: " + mime + "\r\n" +
                               "Content-Length: " + frame.length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    out.write(frame);
                    out.write("\r\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    lastSent = frame;
                    lastSentTime = now;
                }
                Thread.sleep(10);
            }
        } catch (Exception ignored) {
        } finally {
            activeStreamClients.decrementAndGet();
        }
    }

    private static void handleStaticFile(String uri, Map<String, String> headers, OutputStream out) throws IOException {
        int q = uri.indexOf('?');
        if (q > 0) uri = uri.substring(0, q);

        String host = headers != null ? headers.get("host") : null;
        if (uri.equals("/") || uri.isEmpty() || uri.equals("/tesla") || uri.equals("/tesla/") || uri.contains("t.carwith.com") || uri.contains("tespush")) {
            uri = "/tesla.html";
        } else if (host != null && (host.contains("carwith") || host.contains("tespush") || host.contains("101.200.208.6")) && (uri.equals("/index.html") || uri.equals("/"))) {
            uri = "/tesla.html";
        } else if (uri.equals("/index") || uri.equals("/index/") || uri.equals("/admin")) {
            uri = "/index.html";
        }

        File f = new File(webroot, uri);
        if (!f.exists() || f.isDirectory()) {
            if (sContext != null) {
                try {
                    android.content.Context assetCtx = "com.tesla.carwith.virtualizer".equals(sContext.getPackageName()) ? sContext : sContext.createPackageContext("com.tesla.carwith.virtualizer", android.content.Context.CONTEXT_IGNORE_SECURITY);
                    if (assetCtx != null) {
                        String assetPath = "webroot" + (uri.startsWith("/") ? uri : "/" + uri);
                        extractAsset(assetCtx, assetPath, f);
                    }
                } catch (Throwable ignored) {}
            }
        }
        if (!f.exists() || f.isDirectory()) {
            if (uri.contains("tesla")) {
                f = new File(webroot, "tesla.html");
            } else if (uri.equals("/") || !uri.contains(".")) {
                f = new File(webroot, "index.html");
            }
        }

        if (f.exists() && f.isFile()) {
            String ct = "text/html; charset=UTF-8";
            if (f.getName().endsWith(".js")) ct = "application/javascript";
            else if (f.getName().endsWith(".css")) ct = "text/css";
            else if (f.getName().endsWith(".png")) ct = "image/png";
            else if (f.getName().endsWith(".jpg") || f.getName().endsWith(".jpeg")) ct = "image/jpeg";

            out.write(("HTTP/1.1 200 OK\r\n" +
                       "Content-Type: " + ct + "\r\n" +
                       "Content-Length: " + f.length() + "\r\n" +
                       "Access-Control-Allow-Origin: *\r\n" +
                       "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            try (FileInputStream fis = new FileInputStream(f)) {
                byte[] b = new byte[16384];
                int r;
                while ((r = fis.read(b)) != -1) {
                    out.write(b, 0, r);
                }
            }
            out.flush();
        } else if (uri.contains(".html") || uri.equals("/") || !uri.contains(".")) {
            byte[] htmlBytes = getEmbeddedTeslaHtml().getBytes(StandardCharsets.UTF_8);
            out.write(("HTTP/1.1 200 OK\r\n" +
                       "Content-Type: text/html; charset=UTF-8\r\n" +
                       "Content-Length: " + htmlBytes.length + "\r\n" +
                       "Access-Control-Allow-Origin: *\r\n" +
                       "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(htmlBytes);
            out.flush();
        } else {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    private static String getEmbeddedTeslaHtml() {
        return "<!DOCTYPE html>\n" +
               "<html lang=\"zh-CN\">\n" +
               "<head>\n" +
               "<meta charset=\"UTF-8\">\n" +
               "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0, user-scalable=no\">\n" +
               "<title>Tesla CarWith Stream</title>\n" +
               "<style>\n" +
               "* { margin:0; padding:0; box-sizing:border-box; }\n" +
               "body { background:#0a0a0c; color:#fff; font-family:-apple-system,BlinkMacSystemFont,\"Segoe UI\",Roboto,sans-serif; overflow:hidden; width:100vw; height:100vh; display:flex; flex-direction:column; }\n" +
               "#nav { height:40px; background:rgba(20,20,25,0.85); backdrop-filter:blur(10px); display:flex; align-items:center; justify-content:space-between; padding:0 16px; border-bottom:1px solid #222; z-index:100; }\n" +
               "#nav .title { font-size:14px; font-weight:600; color:#e0e0e0; display:flex; align-items:center; gap:8px; }\n" +
               "#nav .dot { width:8px; height:8px; border-radius:50%; background:#00e676; box-shadow:0 0 8px #00e676; }\n" +
               "#nav .controls { display:flex; gap:10px; align-items:center; }\n" +
               "button { background:#1e1e24; border:1px solid #333; color:#eee; border-radius:6px; padding:4px 12px; font-size:12px; cursor:pointer; }\n" +
               "button:active { background:#333; }\n" +
               "#container { flex:1; position:relative; overflow:hidden; display:flex; align-items:center; justify-content:center; }\n" +
               "#stream { max-width:100%; max-height:100%; object-fit:contain; pointer-events:none; }\n" +
               "#touch-layer { position:absolute; top:0; left:0; width:100%; height:100%; z-index:50; touch-action:none; }\n" +
               "#fps { font-size:12px; color:#888; margin-right:8px; }\n" +
               "</style>\n" +
               "</head>\n" +
               "<body>\n" +
               "<div id=\"nav\">\n" +
               "  <div class=\"title\"><div class=\"dot\"></div>Tesla CarWith Box v5.3.11.2</div>\n" +
               "  <div class=\"controls\">\n" +
               "    <span id=\"fps\">FPS: --</span>\n" +
               "    <button onclick=\"sendKey(3)\">主页</button>\n" +
               "    <button onclick=\"sendKey(4)\">返回</button>\n" +
               "    <button onclick=\"sendKey(187)\">多任务</button>\n" +
               "    <button onclick=\"refreshStream()\">刷新</button>\n" +
               "    <button onclick=\"toggleFs()\">全屏</button>\n" +
               "  </div>\n" +
               "</div>\n" +
               "<div id=\"container\">\n" +
               "  <img id=\"stream\" src=\"/stream\" alt=\"CarWith Video Stream\" />\n" +
               "  <div id=\"touch-layer\"></div>\n" +
               "</div>\n" +
               "<script>\n" +
               "var wsTouch = null;\n" +
               "function initWsTouch() {\n" +
               "  try {\n" +
               "    var proto = location.protocol === 'https:' ? 'wss:' : 'ws:';\n" +
               "    wsTouch = new WebSocket(proto + '//' + location.host + '/ws/touch');\n" +
               "  } catch(e) {}\n" +
               "}\n" +
               "initWsTouch();\n" +
               "function postTouch(action, x, y, w, h) {\n" +
               "  var data = { action: action, x: Math.round(x), y: Math.round(y), w: Math.round(w), h: Math.round(h) };\n" +
               "  if (wsTouch && wsTouch.readyState === 1) {\n" +
               "    wsTouch.send(JSON.stringify(data));\n" +
               "  } else {\n" +
               "    fetch('/api/touch?action=' + action + '&x=' + Math.round(x) + '&y=' + Math.round(y) + '&width=' + Math.round(w) + '&height=' + Math.round(h)).catch(function(){});\n" +
               "  }\n" +
               "}\n" +
               "function sendKey(code) {\n" +
               "  fetch('/api/key?action=0&keycode=' + code).then(function() {\n" +
               "    setTimeout(function() { fetch('/api/key?action=1&keycode=' + code); }, 50);\n" +
               "  }).catch(function(){});\n" +
               "}\n" +
               "function refreshStream() {\n" +
               "  var img = document.getElementById('stream');\n" +
               "  img.src = '/stream?t=' + Date.now();\n" +
               "}\n" +
               "function toggleFs() {\n" +
               "  if (!document.fullscreenElement) { document.documentElement.requestFullscreen().catch(function(){}); }\n" +
               "  else { document.exitFullscreen().catch(function(){}); }\n" +
               "}\n" +
               "var touchLayer = document.getElementById('touch-layer');\n" +
               "var img = document.getElementById('stream');\n" +
               "function getCoord(e) {\n" +
               "  var rect = img.getBoundingClientRect();\n" +
               "  var touch = e.touches && e.touches.length > 0 ? e.touches[0] : (e.changedTouches && e.changedTouches.length > 0 ? e.changedTouches[0] : e);\n" +
               "  var x = touch.clientX - rect.left;\n" +
               "  var y = touch.clientY - rect.top;\n" +
               "  return { x: x, y: y, w: rect.width, h: rect.height };\n" +
               "}\n" +
               "touchLayer.addEventListener('touchstart', function(e) {\n" +
               "  e.preventDefault(); var c = getCoord(e); postTouch(0, c.x, c.y, c.w, c.h);\n" +
               "}, { passive: false });\n" +
               "touchLayer.addEventListener('touchmove', function(e) {\n" +
               "  e.preventDefault(); var c = getCoord(e); postTouch(2, c.x, c.y, c.w, c.h);\n" +
               "}, { passive: false });\n" +
               "touchLayer.addEventListener('touchend', function(e) {\n" +
               "  e.preventDefault(); var c = getCoord(e); postTouch(1, c.x, c.y, c.w, c.h);\n" +
               "}, { passive: false });\n" +
               "touchLayer.addEventListener('touchcancel', function(e) {\n" +
               "  e.preventDefault(); var c = getCoord(e); postTouch(1, c.x, c.y, c.w, c.h);\n" +
               "}, { passive: false });\n" +
               "touchLayer.addEventListener('mousedown', function(e) {\n" +
               "  var c = getCoord(e); postTouch(0, c.x, c.y, c.w, c.h);\n" +
               "});\n" +
               "touchLayer.addEventListener('mousemove', function(e) {\n" +
               "  if (e.buttons === 1) { var c = getCoord(e); postTouch(2, c.x, c.y, c.w, c.h); }\n" +
               "});\n" +
               "touchLayer.addEventListener('mouseup', function(e) {\n" +
               "  var c = getCoord(e); postTouch(1, c.x, c.y, c.w, c.h);\n" +
               "});\n" +
               "var frameCount = 0; var lastFpsTime = Date.now();\n" +
               "setInterval(function() {\n" +
               "  var now = Date.now(); var diff = (now - lastFpsTime) / 1000;\n" +
               "  var fpsEl = document.getElementById('fps');\n" +
               "  if (fpsEl && frameCount > 0) { fpsEl.innerText = 'FPS: ' + Math.round(frameCount / diff); }\n" +
               "  frameCount = 0; lastFpsTime = now;\n" +
               "}, 2000);\n" +
               "</script>\n" +
               "</body>\n" +
               "</html>";
    }

    private static void sendJsonResponse(OutputStream out, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        out.write(("HTTP/1.1 200 OK\r\n" +
                   "Content-Type: application/json; charset=UTF-8\r\n" +
                   "Content-Length: " + b.length + "\r\n" +
                   "Access-Control-Allow-Origin: *\r\n" +
                   "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(b);
        out.flush();
    }

    // =========================================================================
    // 实用辅助方法
    // =========================================================================
    private static void writeToFile(String path, String content) {
        try (FileWriter fw = new FileWriter(path, false)) {
            fw.write(content);
        } catch (Exception ignored) {}
    }

    private static String extractString(String json, String key, String def) {
        if (json == null || json.isEmpty()) return def;
        try {
            org.json.JSONObject obj = new org.json.JSONObject(json);
            return obj.optString(key, def);
        } catch (Throwable t) {
            try {
                int i = json.indexOf(key + "=");
                if (i >= 0) {
                    int end = json.indexOf('&', i);
                    if (end < 0) end = json.length();
                    return json.substring(i + key.length() + 1, end).trim();
                }
            } catch (Throwable ignored) {}
            return def;
        }
    }

    private static int extractInt(String json, String key, int def) {
        if (json == null || json.isEmpty()) return def;
        try {
            org.json.JSONObject obj = new org.json.JSONObject(json);
            return obj.optInt(key, def);
        } catch (Throwable t) {
            try {
                int i = json.indexOf(key + "=");
                if (i >= 0) {
                    int end = json.indexOf('&', i);
                    if (end < 0) end = json.length();
                    return (int) Double.parseDouble(json.substring(i + key.length() + 1, end).trim());
                }
            } catch (Throwable ignored) {}
            return def;
        }
    }

    private static Map<String, String> parseQuery(String uri) {
        Map<String, String> m = new HashMap<>();
        int q = uri.indexOf('?');
        if (q >= 0 && q < uri.length() - 1) {
            String qs = uri.substring(q + 1);
            for (String pair : qs.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    m.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
                }
            }
        }
        return m;
    }

    public static boolean isRootGranted() {
        return RootController.isRootGranted();
    }

    public static void requestRootAsync() {
        unblockHotspot();
    }

    public static boolean checkRoot() {
        return RootController.isRootGranted();
    }

    public static String execRootCmd(String cmd) {
        if (RootController.checkLocalRoot()) {
            return RootController.execSu(cmd);
        }
        return "";
    }

    public static String execCmd(String cmd) {
        if (checkRoot()) {
            return execRootCmd(cmd);
        }
        try {
            ProcessBuilder pb = new ProcessBuilder("sh", "-c", cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append("\n");
                }
            }
            boolean finished = p.waitFor(800, TimeUnit.MILLISECONDS);
            if (!finished) {
                p.destroyForcibly();
            }
            return sb.toString().trim();
        } catch (Throwable t) {
            return "";
        }
    }
}
