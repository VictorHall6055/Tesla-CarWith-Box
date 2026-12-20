package com.tesla.carwith;

import android.hardware.input.InputManager;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Tesla CarWith Box Touch Injection Daemon v5.3.11.2
 * 驻留后台的高性能 Root 触控与原生双指缩放注入守护进程。
 * 直接调用系统 InputManager.injectInputEvent，零进程 fork 开销，延迟 <1ms，支持 120Hz 实时跟手拖动与真多点触控。
 */
public class TouchDaemon {
    private static Object sInputManager;
    private static Method sInjectMethod;
    private static Method sSetDisplayIdMethod;
    private static long sDownTime = 0;

    public static void main(String[] args) {
        System.out.println("[TouchDaemon] Initializing Root Touch Daemon...");
        try {
            Class<?> smCls = Class.forName("android.os.ServiceManager");
            IBinder b = (IBinder) smCls.getMethod("getService", String.class).invoke(null, "input");
            Class<?> stubCls = Class.forName("android.hardware.input.IInputManager$Stub");
            sInputManager = stubCls.getMethod("asInterface", IBinder.class).invoke(null, b);

            Method[] methods = sInputManager.getClass().getMethods();
            for (Method m : methods) {
                if (m.getName().equals("injectInputEvent")) {
                    sInjectMethod = m;
                    System.out.println("[TouchDaemon] Found injectInputEvent with params: " + java.util.Arrays.toString(m.getParameterTypes()));
                    break;
                }
            }

            try {
                sSetDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
            } catch (Throwable t1) {
                try {
                    sSetDisplayIdMethod = MotionEvent.class.getMethod("setDisplayId", int.class);
                } catch (Throwable t2) {
                    try {
                        sSetDisplayIdMethod = InputEvent.class.getDeclaredMethod("setDisplayId", int.class);
                        sSetDisplayIdMethod.setAccessible(true);
                    } catch (Throwable t3) {
                        try {
                            sSetDisplayIdMethod = MotionEvent.class.getDeclaredMethod("setDisplayId", int.class);
                            sSetDisplayIdMethod.setAccessible(true);
                        } catch (Throwable ignored) {}
                    }
                }
            }
            System.out.println("[TouchDaemon] sSetDisplayIdMethod = " + sSetDisplayIdMethod);
            System.out.println("[TouchDaemon] InputManager initialized successfully!");
        } catch (Throwable t) {
            System.err.println("[TouchDaemon] Init failed: " + t.getMessage());
            t.printStackTrace();
            return;
        }

        int port = 28888;
        try (ServerSocket server = new ServerSocket(port, 10, InetAddress.getByName("127.0.0.1"))) {
            System.out.println("[TouchDaemon] Server listening on 127.0.0.1:" + port);
            while (true) {
                try {
                    Socket sock = server.accept();
                    sock.setTcpNoDelay(true);
                    new Thread(() -> handleClient(sock)).start();
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            System.err.println("[TouchDaemon] Server socket failed: " + t.getMessage());
        }
    }

    private static void handleClient(Socket sock) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                processCommand(line);
            }
        } catch (Throwable ignored) {
        } finally {
            try { sock.close(); } catch (Throwable ignored) {}
        }
    }

    private static void processCommand(String line) {
        try {
            String[] parts = line.split("\\s+");
            if (parts.length == 0) return;
            String cmd = parts[0].toUpperCase();

            switch (cmd) {
                case "TAP": {
                    // TAP <disp> <x> <y>
                    if (parts.length >= 4) {
                        int disp = Integer.parseInt(parts[1]);
                        float x = Float.parseFloat(parts[2]);
                        float y = Float.parseFloat(parts[3]);
                        long now = SystemClock.uptimeMillis();
                        injectSingle(disp, MotionEvent.ACTION_DOWN, x, y, now, now);
                        SystemClock.sleep(60);
                        injectSingle(disp, MotionEvent.ACTION_UP, x, y, now, SystemClock.uptimeMillis());
                    }
                    break;
                }
                case "TOUCH": {
                    // TOUCH <disp> <action> <x> <y>
                    if (parts.length >= 5) {
                        int disp = Integer.parseInt(parts[1]);
                        int action = Integer.parseInt(parts[2]);
                        float x = Float.parseFloat(parts[3]);
                        float y = Float.parseFloat(parts[4]);
                        long now = SystemClock.uptimeMillis();
                        if (action == MotionEvent.ACTION_DOWN) {
                            sDownTime = now;
                        }
                        long dt = (sDownTime > 0) ? sDownTime : now;
                        injectSingle(disp, action, x, y, dt, now);
                        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                            sDownTime = 0;
                        }
                    }
                    break;
                }
                case "MULTI": {
                    // MULTI <disp> <action> <x0> <y0> <x1> <y1>
                    if (parts.length >= 7) {
                        int disp = Integer.parseInt(parts[1]);
                        int action = Integer.parseInt(parts[2]);
                        float x0 = Float.parseFloat(parts[3]);
                        float y0 = Float.parseFloat(parts[4]);
                        float x1 = Float.parseFloat(parts[5]);
                        float y1 = Float.parseFloat(parts[6]);
                        long now = SystemClock.uptimeMillis();
                        if (action == MotionEvent.ACTION_DOWN) {
                            sDownTime = now;
                        }
                        long dt = (sDownTime > 0) ? sDownTime : now;
                        injectMulti(disp, action, x0, y0, x1, y1, dt, now);
                        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                            sDownTime = 0;
                        }
                    }
                    break;
                }
                case "PINCH": {
                    // PINCH <disp> <in|out> <cx> <cy>
                    if (parts.length >= 5) {
                        int disp = Integer.parseInt(parts[1]);
                        String dir = parts[2];
                        float cx = Float.parseFloat(parts[3]);
                        float cy = Float.parseFloat(parts[4]);
                        execPinchAnimation(disp, "in".equalsIgnoreCase(dir), cx, cy);
                    }
                    break;
                }
                case "SWIPE": {
                    // SWIPE <disp> <x1> <y1> <x2> <y2> <dur>
                    if (parts.length >= 7) {
                        int disp = Integer.parseInt(parts[1]);
                        float x1 = Float.parseFloat(parts[2]);
                        float y1 = Float.parseFloat(parts[3]);
                        float x2 = Float.parseFloat(parts[4]);
                        float y2 = Float.parseFloat(parts[5]);
                        int dur = Integer.parseInt(parts[6]);
                        execSwipeAnimation(disp, x1, y1, x2, y2, dur);
                    }
                    break;
                }
                case "DISMISS": {
                    // DISMISS <disp> - 一键关闭常见车载弹窗 (投屏应用不支持跳转、新桌面布局等)
                    int disp = (parts.length >= 2) ? Integer.parseInt(parts[1]) : 15;
                    execDismissDialogs(disp);
                    break;
                }
            }
        } catch (Throwable t) {
            System.err.println("[TouchDaemon] Process cmd error: " + t.getMessage());
        }
    }

    private static void invokeInject(InputEvent ev) {
        if (sInjectMethod == null) return;
        try {
            if (sInjectMethod.getParameterTypes().length == 2) {
                sInjectMethod.invoke(sInputManager, ev, 0); // 0 = ASYNC
            } else if (sInjectMethod.getParameterTypes().length == 3) {
                sInjectMethod.invoke(sInputManager, ev, 0, 0);
            }
        } catch (Throwable t) {
            System.err.println("[TouchDaemon] invokeInject error: " + t.getMessage());
        }
    }

    private static void injectSingle(int disp, int action, float x, float y, long downTime, long eventTime) {
        MotionEvent ev = MotionEvent.obtain(downTime, eventTime, action, x, y, 1.0f, 1.0f, 0, 1.0f, 1.0f, 0, 0);
        ev.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        if (sSetDisplayIdMethod != null) {
            try {
                sSetDisplayIdMethod.invoke(ev, disp);
            } catch (Throwable ignored) {}
        }
        try {
            invokeInject(ev);
        } finally {
            ev.recycle();
        }
    }

    private static void injectMulti(int disp, int action, float x0, float y0, float x1, float y1, long downTime, long eventTime) {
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
        coords[0].pressure = 1.0f;
        coords[0].size = 1.0f;

        coords[1] = new MotionEvent.PointerCoords();
        coords[1].x = x1;
        coords[1].y = y1;
        coords[1].pressure = 1.0f;
        coords[1].size = 1.0f;

        if (action == MotionEvent.ACTION_DOWN) {
            // 先下发第一指 DOWN
            injectSingle(disp, MotionEvent.ACTION_DOWN, x0, y0, downTime, eventTime);
            // 再下发第二指 POINTER_DOWN (pointer_index = 1)
            int pointerDownAction = MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            MotionEvent ev = MotionEvent.obtain(
                downTime, eventTime, pointerDownAction, 2, props, coords,
                0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
            );
            sendEvent(ev, disp);
            return;
        }

        if (action == MotionEvent.ACTION_UP) {
            // 先下发第二指 POINTER_UP (pointer_index = 1)
            int pointerUpAction = MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            MotionEvent ev = MotionEvent.obtain(
                downTime, eventTime, pointerUpAction, 2, props, coords,
                0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
            );
            sendEvent(ev, disp);
            // 最后下发第一指 UP
            injectSingle(disp, MotionEvent.ACTION_UP, x0, y0, downTime, SystemClock.uptimeMillis());
            return;
        }

        // MOVE (双指同时移动)
        MotionEvent ev = MotionEvent.obtain(
            downTime, eventTime, MotionEvent.ACTION_MOVE, 2, props, coords,
            0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
        );
        sendEvent(ev, disp);
    }

    private static void sendEvent(MotionEvent ev, int disp) {
        if (sSetDisplayIdMethod != null) {
            try {
                sSetDisplayIdMethod.invoke(ev, disp);
            } catch (Throwable ignored) {}
        }
        try {
            invokeInject(ev);
        } finally {
            ev.recycle();
        }
    }

    private static void execSwipeAnimation(int disp, float x1, float y1, float x2, float y2, int dur) {
        dur = Math.max(80, Math.min(600, dur));
        int steps = Math.max(6, dur / 16);
        long start = SystemClock.uptimeMillis();
        injectSingle(disp, MotionEvent.ACTION_DOWN, x1, y1, start, start);

        for (int i = 1; i <= steps; i++) {
            float t = (float) i / (float) steps;
            float curX = x1 + (x2 - x1) * t;
            float curY = y1 + (y2 - y1) * t;
            long now = SystemClock.uptimeMillis();
            injectSingle(disp, MotionEvent.ACTION_MOVE, curX, curY, start, now);
            SystemClock.sleep(dur / steps);
        }

        injectSingle(disp, MotionEvent.ACTION_UP, x2, y2, start, SystemClock.uptimeMillis());
    }

    private static void execPinchAnimation(int disp, boolean zoomIn, float cx, float cy) {
        int steps = 14;
        int stepTime = 16;
        float startDist = zoomIn ? 140f : 520f;
        float endDist = zoomIn ? 520f : 140f;
        long start = SystemClock.uptimeMillis();

        float x0_start = cx - startDist / 2f;
        float x1_start = cx + startDist / 2f;
        injectMulti(disp, MotionEvent.ACTION_DOWN, x0_start, cy, x1_start, cy, start, start);

        for (int i = 1; i <= steps; i++) {
            float t = (float) i / (float) steps;
            float curDist = startDist + (endDist - startDist) * t;
            float curX0 = cx - curDist / 2f;
            float curX1 = cx + curDist / 2f;
            long now = SystemClock.uptimeMillis();
            injectMulti(disp, MotionEvent.ACTION_MOVE, curX0, cy, curX1, cy, start, now);
            SystemClock.sleep(stepTime);
        }

        float x0_end = cx - endDist / 2f;
        float x1_end = cx + endDist / 2f;
        injectMulti(disp, MotionEvent.ACTION_UP, x0_end, cy, x1_end, cy, start, SystemClock.uptimeMillis());
    }

    private static void execDismissDialogs(int disp) {
        long now = SystemClock.uptimeMillis();
        // 1. "知道了" (投屏应用不支持跳转弹窗) - 位于右下角区域 (1340, 550)
        injectSingle(disp, MotionEvent.ACTION_DOWN, 1340f, 550f, now, now);
        SystemClock.sleep(60);
        injectSingle(disp, MotionEvent.ACTION_UP, 1340f, 550f, now, SystemClock.uptimeMillis());

        SystemClock.sleep(80);
        now = SystemClock.uptimeMillis();
        // 2. "立即体验" (新桌面布局引导弹窗) - 位于右侧蓝色胶囊按钮 (1095, 455)
        injectSingle(disp, MotionEvent.ACTION_DOWN, 1095f, 455f, now, now);
        SystemClock.sleep(60);
        injectSingle(disp, MotionEvent.ACTION_UP, 1095f, 455f, now, SystemClock.uptimeMillis());

        SystemClock.sleep(80);
        now = SystemClock.uptimeMillis();
        // 3. "取消" (新桌面布局引导弹窗) - 位于左侧白色胶囊按钮 (825, 455)
        injectSingle(disp, MotionEvent.ACTION_DOWN, 825f, 455f, now, now);
        SystemClock.sleep(60);
        injectSingle(disp, MotionEvent.ACTION_UP, 825f, 455f, now, SystemClock.uptimeMillis());

        SystemClock.sleep(80);
        now = SystemClock.uptimeMillis();
        // 4. 常见居中底部确定/关闭按钮 (960, 550)
        injectSingle(disp, MotionEvent.ACTION_DOWN, 960f, 550f, now, now);
        SystemClock.sleep(60);
        injectSingle(disp, MotionEvent.ACTION_UP, 960f, 550f, now, SystemClock.uptimeMillis());
    }
}
