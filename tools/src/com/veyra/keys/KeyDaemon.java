package com.veyra.keys;

import android.os.SystemClock;
import android.view.KeyEvent;
import java.io.FileInputStream;
import java.io.InputStream;

/**
 * Root-side companion for the pen's "main" (home) key.
 *
 * Why this exists: the vendor framework swallows KEYCODE_HOME in
 * PhoneWindowManager before any window sees it, so com.veyra.pen can never
 * observe a long press of the 202/HOME key, while short presses must keep the
 * native HOME behaviour. This daemon reads the raw adc-keys events and, once a
 * hold crosses the long-press threshold, re-injects the same hold as KEYCODE_MENU
 * (which *is* delivered to apps) with the real down/up timestamps, so the pen app
 * can run its hold-to-play / release-to-stop TTS logic. A hold shorter than the
 * threshold is injected as KEYCODE_HOME: nothing else on this device does it -
 * the framework applies no keylayout to adc-keys at all (raw 202 reaches a window
 * as KEYCODE_UNKNOWN) and the vendor com.keyhold.Ts500Daemon only reads the touch
 * panel (event1), so a short press used to be a dead key.
 *
 * The menu/BACK key (243) needs no help: BACK is delivered normally and the pen
 * app consumes it itself, which also suppresses the native BACK on long press.
 *
 * The volume keys (114/115, same adc-keys device) and the PMIC power key (116 on
 * rk8xx_pwrkey/event0) DO need help. Because neither device declares an alpha key
 * or HOME/BACK/MENU/SEARCH, EventHub classifies them as UNKNOWN and loads *no*
 * keylayout at all (dumpsys input: "KeyLayoutFile:" empty), so the raw evdev code
 * arrives verbatim; 114/115/116 are not AKEYCODEs, they land as AKEYCODE_UNKNOWN
 * and the volume keys / screen lock simply do nothing. keyd mirrors them into the
 * real KEYCODE_VOLUME_UP / KEYCODE_VOLUME_DOWN / KEYCODE_POWER and adds the
 * auto-repeat the adc driver never generates.
 *
 * Run as root: app_process -Djava.class.path=veyra-keys.jar /system/bin \
 *                  com.veyra.keys.KeyDaemon --dev /dev/input/event2
 * Test mode:  ... com.veyra.keys.KeyDaemon --stdin   (feed input_event records)
 */
public final class KeyDaemon {

    private static final int EV_SYN = 0x00;
    private static final int EV_KEY = 0x01;

    /** adc-keys codes for the main (home) key: DT value plus the +40 variant. */
    private static final int[] MAIN_KEY_CODES = {242, 202};
    /** adc-keys codes for the menu key. */
    private static final int[] MENU_KEY_CODES = {243, 203};
    /**
     * adc-keys volume keys: the driver offsets the main/menu keys by +40 but reports
     * volume as declared - accept both so an offsetting firmware keeps working.
     */
    private static final int[] VOL_UP_CODES = {115, 155};
    private static final int[] VOL_DOWN_CODES = {114, 154};
    /** rk8xx_pwrkey (event0) power key. */
    private static final int[] POWER_CODES = {116};
    private final int injectKey;
    private final int thresholdMs;

    private final int backKey;
    private final boolean mirrorBack;
    private final int homeKey;
    private final boolean injectHome;
    private final int volUpKey, volDownKey, powerKey;
    private final boolean injectVolume, injectPower;
    private final int repeatDelayMs, repeatMs;

    private volatile boolean mainHeld;
    /** true once this press has been claimed by either the MENU (long) or HOME (short) path */
    private volatile boolean mainResolved;
    private long mainDownAt;
    private volatile boolean menuHeld;
    private long menuDownAt;
    private final Hold volUp = new Hold(), volDown = new Hold();
    private volatile boolean powerHeld;
    private long powerDownAt;

    /** bookkeeping for one physical key press */
    private static final class Hold {
        volatile boolean held;
        long downAt;
    }

    KeyDaemon(int injectKey, int backKey, int homeKey, int thresholdMs, boolean mirrorBack,
              boolean injectHome, boolean injectVolume, boolean injectPower,
              int repeatDelayMs, int repeatMs) {
        this.injectKey = injectKey;
        this.backKey = backKey;
        this.homeKey = homeKey;
        this.thresholdMs = thresholdMs;
        this.mirrorBack = mirrorBack;
        this.injectHome = injectHome;
        this.volUpKey = KeyEvent.KEYCODE_VOLUME_UP;
        this.volDownKey = KeyEvent.KEYCODE_VOLUME_DOWN;
        this.powerKey = KeyEvent.KEYCODE_POWER;
        this.injectVolume = injectVolume;
        this.injectPower = injectPower;
        this.repeatDelayMs = repeatDelayMs;
        this.repeatMs = repeatMs;
    }

    public static void main(String[] args) throws Exception {
        java.util.List<String> devs = new java.util.ArrayList<String>();
        boolean stdin = false;
        int injectKey = KeyEvent.KEYCODE_MENU;
        int backKey = KeyEvent.KEYCODE_BACK;
        int homeKey = KeyEvent.KEYCODE_HOME;
        boolean mirrorBack = true;
        boolean injectHome = true;
        boolean injectVolume = true;
        boolean injectPower = true;
        int repeatDelay = 400, repeatMs = 130;
        int threshold = 500;
        int rec = recordSizeForArch();
        int feed = -1, feedMenu = -1;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--dev")) devs.add(args[++i]);
            else if (a.equals("--stdin")) stdin = true;
            else if (a.equals("--inject")) injectKey = Integer.parseInt(args[++i]);
            else if (a.equals("--back")) backKey = Integer.parseInt(args[++i]);
            else if (a.equals("--home")) homeKey = Integer.parseInt(args[++i]);
            else if (a.equals("--no-back")) mirrorBack = false;
            else if (a.equals("--no-home")) injectHome = false;
            else if (a.equals("--no-volume")) injectVolume = false;
            else if (a.equals("--no-power")) injectPower = false;
            else if (a.equals("--repeat")) repeatMs = Integer.parseInt(args[++i]);
            else if (a.equals("--ms")) threshold = Integer.parseInt(args[++i]);
            else if (a.equals("--rec")) rec = Integer.parseInt(args[++i]);
            else if (a.equals("--feed")) feed = Integer.parseInt(args[++i]);
            else if (a.equals("--feed-menu")) feedMenu = Integer.parseInt(args[++i]);
            else System.out.println("ignoring unknown arg: " + a);
        }
        if (devs.isEmpty()) devs.add("/dev/input/event2");
        if (stdin) { devs.clear(); devs.add("<stdin>"); }
        KeyDaemon d = new KeyDaemon(injectKey, backKey, homeKey, threshold, mirrorBack,
                injectHome, injectVolume, injectPower, repeatDelay, repeatMs);
        if (feed >= 0 || feedMenu >= 0) {
            // self test without hardware: mimic a physical press of `feed` ms
            if (feed >= 0) {
                System.out.println("keyd: feeding a synthetic " + feed + "ms main-key hold");
                d.handleMain(1);
                Thread.sleep(feed);
                d.handleMain(0);
            }
            if (feedMenu >= 0) {
                System.out.println("keyd: feeding a synthetic " + feedMenu + "ms menu-key hold");
                d.handleMenu(1);
                Thread.sleep(feedMenu);
                d.handleMenu(0);
            }
            Thread.sleep(200);
            return;
        }
        final int recSize = rec;
        System.out.println("keyd: watching " + devs + " volume=" + injectVolume
                + " power=" + injectPower + " repeat=" + repeatDelay + "+" + repeatMs + "ms");
        java.util.List<Thread> readers = new java.util.ArrayList<Thread>();
        for (final String dev : devs) {
            Thread t = new Thread(new Runnable() {
                @Override public void run() { d.openAndLoop(dev, recSize); }
            }, "keyd-" + dev);
            readers.add(t);
            t.start();
        }
        // the readers are non-daemon: once every node is gone the process exits and
        // init (class core) respawns it
        for (Thread t : readers) t.join();
    }

    /** Opens one evdev node and feeds it until it goes away. */
    void openAndLoop(String dev, int recSize) {
        InputStream in = null;
        boolean stdinDev = "<stdin>".equals(dev);
        try {
            in = stdinDev ? System.in : new FileInputStream(dev);
            loop(in, recSize);
        } catch (Exception e) {
            System.out.println("keyd: " + dev + " unavailable: " + e);
        } finally {
            if (in != null && !stdinDev) { try { in.close(); } catch (Exception ignored) {} }
        }
    }

    /**
     * struct input_event is 16 bytes for 32-bit clients and 24 bytes for 64-bit ones
     * (the kernel compat layer rewrites the timeval), so the bitness of *this* process
     * decides the record size. Run under app_process64 => 24, app_process => 16.
     */
    private static int recordSizeForArch() {
        String arch = System.getProperty("os.arch", "");
        return arch.contains("64") ? 24 : 16;
    }

    void loop(InputStream in, int recSize) throws Exception {
        System.out.println("keyd: reading events, record size " + recSize + " bytes");
        byte[] rec = new byte[recSize];
        while (true) {
            int n = readFully(in, rec);
            if (n < recSize) { System.out.println("keyd: device closed"); return; }
            int type = u16(rec, recSize - 8);
            int code = u16(rec, recSize - 6);
            int value = s32(rec, recSize - 4);
            if (type != EV_KEY) continue;
            if (matches(MAIN_KEY_CODES, code)) handleMain(value);
            else if (matches(MENU_KEY_CODES, code)) handleMenu(value);
            else if (matches(VOL_UP_CODES, code)) handleVol(volUp, volUpKey, value);
            else if (matches(VOL_DOWN_CODES, code)) handleVol(volDown, volDownKey, value);
            else if (matches(POWER_CODES, code)) handlePower(value);
        }
    }

    // ---- main (home) key ----

    private void handleMain(int value) {
        if (value == 0) {           // released
            if (!mainHeld) return;
            mainHeld = false;
            shortPressHome();
            return;
        }
        if (value != 1 || mainHeld) return;   // ignore autorepeat / spurious
        mainHeld = true;
        mainResolved = false;
        mainDownAt = SystemClock.uptimeMillis();
        Thread worker = new Thread(this::holdMain, "keyd-main");
        worker.setDaemon(true);
        worker.start();
    }

    /** A hold shorter than the threshold keeps the native HOME semantics. */
    private void shortPressHome() {
        if (!injectHome) return;
        long now = SystemClock.uptimeMillis();
        synchronized (this) {
            if (mainResolved) return;
            mainResolved = true;
            try {
                Inject.key(homeKey, KeyEvent.ACTION_DOWN, mainDownAt, mainDownAt);
                Inject.key(homeKey, KeyEvent.ACTION_UP, mainDownAt, now);
                System.out.println("keyd: main tap " + (now - mainDownAt) + "ms -> HOME");
            } catch (Exception e) {
                System.out.println("keyd: inject failed: " + e);
            }
        }
    }

    /** Waits for the threshold, mirrors the rest of the hold into KEYCODE_MENU. */
    private void holdMain() {
        long downAt = mainDownAt;
        long wait = thresholdMs - (SystemClock.uptimeMillis() - downAt);
        if (wait > 0) {
            try { Thread.sleep(wait); } catch (InterruptedException ignored) { return; }
        }
        if (!mainHeld) return;                 // released before the threshold
        long now = SystemClock.uptimeMillis();
        synchronized (this) {
            if (!mainHeld || mainResolved) return;
            mainResolved = true;
        }
        try {
            Inject.key(injectKey, KeyEvent.ACTION_DOWN, downAt, now);
            System.out.println("keyd: main hold " + (now - downAt) + "ms -> MENU down");
            while (mainHeld) Thread.sleep(20);
            now = SystemClock.uptimeMillis();
            Inject.key(injectKey, KeyEvent.ACTION_UP, downAt, now);
            System.out.println("keyd: MENU up after " + (now - downAt) + "ms");
        } catch (Exception e) {
            System.out.println("keyd: inject failed: " + e);
        }
    }

    // ---- menu key ----

    /** Mirrors a menu-key press into KEYCODE_BACK for the whole hold, real timestamps. */
    private void handleMenu(int value) {
        if (!mirrorBack) return;
        if (value == 0) {
            if (!menuHeld) return;
            menuHeld = false;
            long now = SystemClock.uptimeMillis();
            try {
                Inject.key(backKey, KeyEvent.ACTION_UP, menuDownAt, now);
                System.out.println("keyd: menu release -> BACK up after " + (now - menuDownAt) + "ms");
            } catch (Exception e) {
                System.out.println("keyd: inject failed: " + e);
            }
            return;
        }
        if (value != 1 || menuHeld) return;
        menuHeld = true;
        menuDownAt = SystemClock.uptimeMillis();
        try {
            Inject.key(backKey, KeyEvent.ACTION_DOWN, menuDownAt, menuDownAt);
            System.out.println("keyd: menu press -> BACK down");
        } catch (Exception e) {
            System.out.println("keyd: inject failed: " + e);
        }
    }

    // ---- volume keys ----

    /**
     * One physical press = one clean DOWN/UP tap: adc-keys never emits EV_REP, and
     * leaving a DOWN open while tapping again would confuse KeyInputMapper. While the
     * key stays down we keep tapping so a hold walks the whole scale.
     */
    private void handleVol(final Hold hold, final int keyCode, int value) {
        if (!injectVolume) return;
        if (value == 0) { hold.held = false; return; }
        if (value != 1 || hold.held) return;
        hold.held = true;
        hold.downAt = SystemClock.uptimeMillis();
        tap(hold.downAt, keyCode);
        System.out.println("keyd: volume key " + keyCode);
        if (repeatMs <= 0) return;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    long wait = repeatDelayMs - (SystemClock.uptimeMillis() - hold.downAt);
                    if (wait > 0) Thread.sleep(wait);
                    while (hold.held) {
                        tap(SystemClock.uptimeMillis(), keyCode);
                        Thread.sleep(repeatMs);
                    }
                } catch (InterruptedException ignored) {}
            }
        }, "keyd-vol");
        t.setDaemon(true);
        t.start();
    }

    private static void tap(long at, int keyCode) {
        try {
            Inject.key(keyCode, KeyEvent.ACTION_DOWN, at, at);
            Inject.key(keyCode, KeyEvent.ACTION_UP, at, at + 15);
        } catch (Exception e) {
            System.out.println("keyd: inject failed: " + e);
        }
    }

    // ---- power key (screen lock) ----

    /**
     * Mirror the PMIC power key into KEYCODE_POWER so PhoneWindowManager can do what it
     * always does with it: short press sleeps (and wakes again), long press opens the
     * power menu. POWER is a wake key in the input policy, so the asleep -> awake
     * direction works from the keycode alone (KeyEvent.FLAG_WAKE only exists on API 33).
     */
    private void handlePower(int value) {
        if (!injectPower) return;
        if (value == 0) {
            if (!powerHeld) return;
            powerHeld = false;
            long now = SystemClock.uptimeMillis();
            try {
                Inject.key(powerKey, KeyEvent.ACTION_UP, powerDownAt, now);
                System.out.println("keyd: power release -> POWER up after "
                        + (now - powerDownAt) + "ms");
            } catch (Exception e) {
                System.out.println("keyd: inject failed: " + e);
            }
            return;
        }
        if (value != 1 || powerHeld) return;
        powerHeld = true;
        powerDownAt = SystemClock.uptimeMillis();
        try {
            Inject.key(powerKey, KeyEvent.ACTION_DOWN, powerDownAt, powerDownAt);
            System.out.println("keyd: power press -> POWER down");
        } catch (Exception e) {
            System.out.println("keyd: inject failed: " + e);
        }
    }

    // ---- evdev helpers ----

    private static boolean matches(int[] codes, int code) {
        for (int c : codes) if (c == code) return true;
        return false;
    }

    private static int readFully(InputStream in, byte[] out) throws Exception {
        int off = 0;
        while (off < out.length) {
            int n = in.read(out, off, out.length - off);
            if (n < 0) return off;
            off += n;
        }
        return off;
    }

    private static int u16(byte[] b, int at) {
        return (b[at] & 0xff) | ((b[at + 1] & 0xff) << 8);
    }

    private static int s32(byte[] b, int at) {
        return (b[at] & 0xff) | ((b[at + 1] & 0xff) << 8)
                | ((b[at + 2] & 0xff) << 16) | ((b[at + 3] & 0xff) << 24);
    }
}
