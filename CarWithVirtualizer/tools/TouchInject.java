import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.HashMap;

/**
 * Multi-display multi-touch injector.
 * Gesture state is per displayId so home + app can run in parallel.
 * Protocol: DID <id> | DOWN x y | MOVE x y | UP x y | TAP x y | P2...
 */
public class TouchInject {
    static Object im;
    static Method inject;

    static class G {
        long downTime;
        boolean down;
        float x, y;
    }
    static final HashMap<Integer, G> states = new HashMap<>();
    static int disp = 0;

    // two-finger (global for simplicity)
    static boolean two = false;
    static long twoDownTime;
    static int p0x, p0y, p1x, p1y;

    public static void main(String[] args) {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder b = (IBinder) sm.getMethod("getService", String.class).invoke(null, "input");
            Class<?> stub = Class.forName("android.hardware.input.IInputManager$Stub");
            im = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
            for (Method m : im.getClass().getMethods()) {
                if ("injectInputEvent".equals(m.getName()) && m.getParameterCount() >= 2) {
                    inject = m;
                    break;
                }
            }
            Log.i("TouchInject", "ready multi-disp im=" + (im != null));
        } catch (Throwable t) {
            Log.e("TouchInject", "init", t);
        }
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
            String line;
            while ((line = in.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                try { handle(line); } catch (Throwable t) { Log.e("TouchInject", line, t); }
            }
        } catch (Throwable t) {
            Log.e("TouchInject", "loop", t);
        }
    }

    static synchronized G g(int id) {
        G s = states.get(id);
        if (s == null) {
            s = new G();
            states.put(id, s);
        }
        return s;
    }

    static void handle(String line) throws Exception {
        String[] p = line.split("\\s+");
        String c = p[0];
        if ("DID".equals(c)) {
            disp = Integer.parseInt(p[1]);
        } else if ("DOWN".equals(c)) {
            G s = g(disp);
            s.down = true;
            s.downTime = SystemClock.uptimeMillis();
            s.x = f(p[1]); s.y = f(p[2]);
            send(disp, s.downTime, MotionEvent.ACTION_DOWN, s.x, s.y);
        } else if ("MOVE".equals(c)) {
            G s = g(disp);
            s.x = f(p[1]); s.y = f(p[2]);
            if (!s.down) {
                s.down = true;
                s.downTime = SystemClock.uptimeMillis();
                send(disp, s.downTime, MotionEvent.ACTION_DOWN, s.x, s.y);
            } else {
                send(disp, s.downTime, MotionEvent.ACTION_MOVE, s.x, s.y);
            }
        } else if ("UP".equals(c)) {
            G s = g(disp);
            s.x = f(p[1]); s.y = f(p[2]);
            send(disp, s.downTime, MotionEvent.ACTION_UP, s.x, s.y);
            s.down = false;
        } else if ("TAP".equals(c)) {
            G s = g(disp);
            s.downTime = SystemClock.uptimeMillis();
            s.x = f(p[1]); s.y = f(p[2]);
            send(disp, s.downTime, MotionEvent.ACTION_DOWN, s.x, s.y);
            SystemClock.sleep(18);
            send(disp, s.downTime, MotionEvent.ACTION_UP, s.x, s.y);
            s.down = false;
        } else if ("P2DOWN".equals(c)) {
            G s = g(disp);
            p0x = i(p[1]); p0y = i(p[2]); p1x = i(p[3]); p1y = i(p[4]);
            if (!s.down) {
                s.down = true;
                s.downTime = SystemClock.uptimeMillis();
                s.x = p0x; s.y = p0y;
                send(disp, s.downTime, MotionEvent.ACTION_DOWN, p0x, p0y);
            }
            // POINTER_DOWN 必须继承第一指 downTime，否则地图会把它当作新的手势并抖动。
            two = true;
            twoDownTime = s.downTime;
            send2(disp, twoDownTime, MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT));
        } else if ("P2MOVE".equals(c)) {
            p0x = i(p[1]); p0y = i(p[2]); p1x = i(p[3]); p1y = i(p[4]);
            if (two) send2(disp, twoDownTime, MotionEvent.ACTION_MOVE);
        } else if ("P2UP".equals(c)) {
            G s = g(disp);
            if (p.length >= 3) { p0x = i(p[1]); p0y = i(p[2]); }
            if (two) {
                send2(disp, twoDownTime, MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT));
                // POINTER_UP 后必须补最终 ACTION_UP，旧版会遗留第一指按住，导致旋转/缩放很难结束。
                send(disp, twoDownTime, MotionEvent.ACTION_UP, p0x, p0y);
            }
            two = false;
            s.down = false;
        }
    }

    static float f(String s) { return Float.parseFloat(s); }
    static int i(String s) { return Integer.parseInt(s); }

    static void send(int dispId, long downTime, int action, float x, float y) throws Exception {
        if (inject == null) return;
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        props[0] = new MotionEvent.PointerProperties();
        props[0].id = 0; props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords[] co = new MotionEvent.PointerCoords[1];
        co[0] = new MotionEvent.PointerCoords();
        co[0].x = x; co[0].y = y;
        co[0].pressure = action == MotionEvent.ACTION_UP ? 0f : 1f;
        co[0].size = 1f;
        MotionEvent ev = MotionEvent.obtain(downTime, now, action, 1, props, co, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try { MotionEvent.class.getMethod("setDisplayId", int.class).invoke(ev, dispId); } catch (Throwable ignored) {}
        Object res = inject.invoke(im, ev, 0);
        ev.recycle();
        Log.i("TouchInject", "d" + dispId + " act=" + action + " (" + (int)x + "," + (int)y + ") -> " + res);
    }

    static void send2(int dispId, long downTime, int action) throws Exception {
        if (inject == null) return;
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[2];
        MotionEvent.PointerCoords[] co = new MotionEvent.PointerCoords[2];
        for (int k = 0; k < 2; k++) {
            props[k] = new MotionEvent.PointerProperties();
            props[k].id = k; props[k].toolType = MotionEvent.TOOL_TYPE_FINGER;
            co[k] = new MotionEvent.PointerCoords();
            co[k].x = (k == 0) ? p0x : p1x;
            co[k].y = (k == 0) ? p0y : p1y;
            boolean upPointer = action == MotionEvent.ACTION_POINTER_UP && k == 1;
            co[k].pressure = upPointer ? 0f : 1f;
            co[k].size = 1f;
        }
        MotionEvent ev = MotionEvent.obtain(downTime, now, action, 2, props, co, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try { MotionEvent.class.getMethod("setDisplayId", int.class).invoke(ev, dispId); } catch (Throwable ignored) {}
        inject.invoke(im, ev, 0);
        ev.recycle();
    }
}
