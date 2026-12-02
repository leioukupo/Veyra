package com.veyra.keys;

import android.os.SystemClock;
import android.view.InputEvent;
import android.view.KeyEvent;
import java.lang.reflect.Method;

/**
 * Root-side key injection (same trick the vendor ts500 KeyHold daemon uses).
 * Run from app_process so the framework treats the caller as a privileged uid and
 * allows injectInputEvent.
 *
 * CLI: com.veyra.keys.Inject &lt;keycode&gt; [holdMs]
 *      injects a key press held for holdMs (default 0 = instant down+up).
 */
public final class Inject {

    private static Object sTarget;
    private static Method sInject;

    /**
     * Locate an injectInputEvent(InputEvent, int) entry point. InputManager is the
     * documented system path; WindowManagerGlobal is kept as a fallback for older or
     * vendor-patched frameworks.
     */
    private static synchronized Method injector() throws Exception {
        if (sInject != null) return sInject;
        Exception last = new NoSuchMethodException("no injectInputEvent(InputEvent, int) found");
        try {
            Object im = Class.forName("android.hardware.input.InputManager")
                    .getMethod("getInstance").invoke(null);
            Method m = findInject(im);
            sTarget = im; sInject = m;
            System.out.println("inject: android.hardware.input.InputManager");
            return m;
        } catch (Exception e) { last = e; }
        Object wm = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getWindowManagerService").invoke(null);
        if (wm == null) throw new IllegalStateException("window manager service unavailable");
        Method m = findInject(wm);
        sTarget = wm; sInject = m;
        System.out.println("inject: android.view.WindowManagerGlobal");
        return m;
    }

    private static Method findInject(Object target) throws NoSuchMethodException {
        for (Method m : target.getClass().getMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("injectInputEvent") && p.length == 2
                    && InputEvent.class.isAssignableFrom(p[0]) && p[1] == int.class) {
                return m;
            }
        }
        throw new NoSuchMethodException(target.getClass().getName() + " has no injectInputEvent");
    }

    /** Injects one key event; downTime/eventTime are uptimeMillis-based. */
    public static void key(int keyCode, int action, long downTime, long eventTime) throws Exception {
        key(keyCode, action, downTime, eventTime, 0);
    }

    /** Same, with KeyEvent flags (e.g. FLAG_WAKE so a wake key wakes the panel). */
    public static void key(int keyCode, int action, long downTime, long eventTime, int flags)
            throws Exception {
        KeyEvent e = new KeyEvent(downTime, eventTime, action, keyCode, 0, 0, 0, 0, flags);
        injector().invoke(sTarget, e, 0); // INJECT_INPUT_EVENT_MODE_ASYNC
    }

    /** Convenience: press a key for holdMs, keeping the real hold duration visible to the app. */
    public static void press(int keyCode, long holdMs) throws Exception {
        long down = SystemClock.uptimeMillis();
        key(keyCode, KeyEvent.ACTION_DOWN, down, down);
        if (holdMs > 0) Thread.sleep(holdMs);
        long up = SystemClock.uptimeMillis();
        key(keyCode, KeyEvent.ACTION_UP, down, up);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("usage: Inject <keycode> [holdMs]");
            return;
        }
        try {
            int code = Integer.parseInt(args[0]);
            long hold = args.length > 1 ? Long.parseLong(args[1]) : 0;
            press(code, hold);
            System.out.println("injected keycode=" + code + " hold=" + hold + "ms");
        } catch (Exception e) {
            System.out.println("inject failed: " + e);
        }
    }
}
