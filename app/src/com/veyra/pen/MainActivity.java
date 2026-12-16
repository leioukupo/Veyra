package com.veyra.pen;

import android.util.Log;
import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Html;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.view.MotionEvent;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Default home launcher with three touch tabs:
 *   1 app list  |  2 AI voice dialog (default)
 *
 * Hardware keys (keylayout: 202 -> HOME, 203 -> BACK):
 *   short press : HOME -> home tab, BACK -> back to home tab
 *   long press  : BACK  = listen; letting go does not cut it off, the mic stays open
 *                 until the speaker pauses (asr_vad_ms, see AsrLink.vadEnded)
 *                 HOME  = replay the last answer; release keeps it playing, press
 *                 again to stop. While listening it ends the utterance immediately.
 */
public class MainActivity extends Activity implements UiHub.Sink {

    private static final int BG       = 0xFF101418;
    private static final int CARD     = 0xFF1A2129;
    private static final int TX       = 0xFFE8ECEF;
    private static final int DIM      = 0xFF8A94A0;
    private static final int ACCENT   = 0xFF4CC2FF;
    private static final int OK       = 0xFF43D17A;
    private static final int BAD      = 0xFFff6b6b;

    private enum AiState { IDLE, LISTENING, THINKING, SPEAKING, ERROR }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private static final boolean DBG_KEY = true;

    // tabs / pages
    private GridView appsGrid;
    private LinearLayout aiPage;
    private TextView tabApps, tabAi;

    // ai page widgets
    private View dotAsr, dotTts, dotAi;
    /** battery lamp + its percentage, right after GW (sticky ACTION_BATTERY_CHANGED) */
    private View batteryDot;
    private TextView batteryLabel;
    private boolean batteryRegistered = false;
    private FrameLayout aiCenter;
    private TextView idleView, subtitleView, thinkView, speakText, errorView;
    /** what the AI turn is busy with while no answer text is on screen */
    private String aiPhase;
    /**
     * Is a request really in flight? A closed take sets THINKING before the transcript
     * comes back, and a take with nothing voiced never sends anything (AsrLink skips
     * whisper) - so THINKING without this flag means "还在等识别", not "AI 在想".
     */
    private boolean askRouted;
    /** call mode is live (the mic stays open for the whole conversation) */
    private boolean callOn;
    private TextView callBar;
    private WaveView listenWave, speakWave;
    // history is a pull-down drawer now (no bottom 历史/清空 buttons)
    private View historyDrawer;
    private TextView historyText;
    private boolean drawerOpen, drawerDragging;
    private float dragStartY, dragStartTx, dragStartX, dragDy, dragDx;
    // ---- horizontal page swipe ----
    private static final int SWIPE_NONE = 0, SWIPE_SLIDE = 1, SWIPE_VERTICAL = 2;
    private int swipeMode = SWIPE_NONE;
    private float swipeX, swipeY, swipeLastX, swipeLastT, swipeVel;
    private View slideFrom, slideTo;
    private final int[] hostLoc = new int[2];
    private LinearLayout listenWrap, speakWrap;
    private TextView lightLabelAi;

    /** is the speaker busy right now, so the next 「播报」 press means 「打断」 */
    private boolean ttsOn;

    // state
    private int page = UiHub.PAGE_AI;
    private AiState aiState = AiState.IDLE;
    private final StringBuilder aiAnswer = new StringBuilder();

    // Key handling. /system/usr/keylayout/adc-keys.kl keeps the vendor mapping
    // (main key -> HOME, menu key -> BACK, both +WAKE), so short presses stay native
    // HOME/BACK. The vendor framework hands HOME to PhoneWindowManager and never to a
    // window, so a long press of the main key cannot be seen here: the root companion
    // (tools/src/com/veyra/keys/KeyDaemon.java) re-injects that hold as MENU, which *is*
    // delivered. SEARCH is accepted too because some firmwares map the menu key to it.
    // BACK/HOME remain as fallbacks on stock ROMs where they do reach the window.
    private static final int KEY_TALK = KeyEvent.KEYCODE_SEARCH;
    private static final int KEY_REPLAY = KeyEvent.KEYCODE_MENU;
    /** the adc-keys driver reports each press twice: 242/243 are mapped to HOME/BACK by
     *  the .kl, the DT-declared 202/203 map to nothing (KEYCODE_UNKNOWN) */
    private static final int SCAN_TALK = 203, SCAN_REPLAY = 202;
    private FrameLayout rootView;
    private FrameLayout pageHost;   // the swipeable page container
    private int pendingKey = -1;
    private boolean longPressed = false;
    private boolean endedTake = false;   // the hold already closed the mic: UP must not re-arm it
    private static final int LONG_PRESS_MS = 500;

    private boolean isTalkKey(int c)   { return c == KEY_TALK || c == KeyEvent.KEYCODE_BACK; }
    private boolean isReplayKey(int c) { return c == KEY_REPLAY || c == KeyEvent.KEYCODE_HOME; }
    private final Runnable longPressRunnable = new Runnable() {
        @Override public void run() {
            if (DBG_KEY) Log.d("VeyraKey", "LONGPRESS fired pending=" + pendingKey);
            longPressed = true;
            if (isTalkKey(pendingKey)) {
                if (ConfigStore.get(MainActivity.this).asrBase().isEmpty()) {
                    // no GPU on site: ASR (and with it voice input) is simply not
                    // deployed - say so instead of entering a dead "listening" state
                    showError("ASR 未配置：语音不可用（Web 页可用文字对话）");
                    return;
                }
                if (ConfigStore.get(MainActivity.this).callMode()) {
                    // one hold = 拿起听筒, next hold = 挂断; onCallState mirrors the result
                    UiHub.cmdCallToggle();
                } else if (aiState == AiState.LISTENING) {
                    // already listening + hold again = 「我说完了」: end it right away
                    endedTake = true;
                    UiHub.cmdListenToggle();
                    showWaitingForAsr();
                } else {
                    endedTake = false;
                    UiHub.cmdListenToggle();
                    setAiState(AiState.LISTENING);
                }
            } else if (isReplayKey(pendingKey)) {
                if (ConfigStore.get(MainActivity.this).ttsBase().isEmpty()) {
                    showError("TTS 未配置：无语音播报服务");
                    return;
                }
                UiHub.cmdTtsHold();
            }
        }
    };

    // ---------------- setup ----------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (DBG_KEY) {
            getWindow().getDecorView().setOnKeyListener((v, keyCode, ev) -> {
                Log.d("VeyraKey", "decorOnKey code=" + keyCode + " action=" + ev.getAction());
                return false;
            });
        }
        buildUi();
        UiHub.setSink(this);
        setAiState(AiState.IDLE);
        loadAppsAsync();
        applyStatesFromMetrics();
        watchBattery();
        // The home UI is the de-facto always-on surface; make sure the core
        // service (Web :8080, ASR/TTS/AI/GW clients) is running even after a
        // force-stop or reinstall, not only after a reboot.
        startService(new Intent(this, CoreService.class));
    }

    @Override
    protected void onResume() {
        super.onResume();
        UiHub.setSink(this);
        UiHub.cmdSetCurrentPage(page);   // re-announce after a service restart
        handler.removeCallbacks(lightPoll);
        handler.post(lightPoll);
        if (idleView != null) idleView.setText(idleHint());
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(lightPoll);
    }

    @Override
    protected void onDestroy() {
        if (batteryRegistered) {
            try { unregisterReceiver(batteryRx); } catch (Exception ignored) {}
            batteryRegistered = false;
        }
        handler.removeCallbacksAndMessages(null);
        if (UiHub.getSink() == this) UiHub.setSink(null);
        super.onDestroy();
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private TextView tv(String text, int sizeSp, int color, Typeface tf) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        t.setTextColor(color);
        if (tf != null) t.setTypeface(tf);
        return t;
    }

    private TextView button(String text) {
        TextView b = tv(text, 13, TX, Typeface.DEFAULT_BOLD);
        int p = dp(8);
        b.setPadding(p, p / 2, p, p / 2);
        b.setBackground(makeCard());
        b.setOnClickListener(v -> {});
        return b;
    }

    private android.graphics.drawable.GradientDrawable makeCard() {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(CARD);
        g.setCornerRadius(dp(8));
        return g;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        rootView = root;
        root.setFocusable(true);
        root.setFocusableInTouchMode(true);
        root.setOnKeyListener((v, keyCode, ev) -> {
            if (DBG_KEY) Log.d("VeyraKey", "rootOnKey code=" + keyCode + " action=" + ev.getAction() + " repeat=" + ev.getRepeatCount());
            return handleKey(ev);
        });

        // ---- page host (fills above the tab bar)
        FrameLayout host = new FrameLayout(this);
        pageHost = host;
        FrameLayout.LayoutParams hostLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        hostLp.bottomMargin = dp(44);   // == tab bar height, keeps the last row tappable
        root.addView(host, hostLp);

        // ---- page 1: apps
        appsGrid = new GridView(this);
        appsGrid.setNumColumns(2);
        appsGrid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        appsGrid.setFastScrollEnabled(false);
        host.addView(appsGrid, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        hide(appsGrid);

        // ---- page 2: AI
        aiPage = new LinearLayout(this);
        aiPage.setOrientation(LinearLayout.VERTICAL);
        aiPage.setBackgroundColor(BG);
        host.addView(aiPage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // lights row
        LinearLayout lights = new LinearLayout(this);
        lights.setOrientation(LinearLayout.HORIZONTAL);
        lights.setPadding(dp(8), dp(10), dp(8), dp(6));
        lights.setGravity(Gravity.CENTER_VERTICAL);
        dotAsr = addLight(lights, "ASR");
        dotTts = addLight(lights, "TTS");
        dotAi  = addLight(lights, "AI");
        addBatteryLight(lights);
        // WRAP_CONTENT: the row used to be pinned to 22dp, which sliced the top and
        // bottom off the status dots (2026-12-02: 顶部状态圆显示不全)
        aiPage.addView(lights, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // call-mode banner: only visible while the mic is open for a whole conversation
        callBar = tv("通话中 · 直接说话就行 · 短按 203 打断 · 长按 203 挂断",
                12, ACCENT, Typeface.DEFAULT_BOLD);
        callBar.setGravity(Gravity.CENTER);
        callBar.setBackgroundColor(0x224CC2FF);
        callBar.setPadding(dp(8), dp(5), dp(8), dp(5));
        callBar.setVisibility(View.GONE);
        aiPage.addView(callBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // center: 5 state views
        aiCenter = new FrameLayout(this);
        idleView = tv(idleHint(), 13, DIM, null);
        idleView.setGravity(Gravity.CENTER);
        idleView.setLineSpacing(dp(6), 1f);
        aiCenter.addView(idleView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        listenWrap = listenViewWrap(aiCenter, (listenWave = new WaveView(this)), (subtitleView = tv("", 18, TX, Typeface.DEFAULT_BOLD)));
        thinkView = tv("正在思考…", 15, DIM, null);
        thinkView.setGravity(Gravity.CENTER);
        aiCenter.addView(thinkView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        hide(thinkView);

        speakWrap = speakViewWrap(aiCenter, (speakWave = new WaveView(this)), (speakText = tv("", 15, TX, null)));
        speakText.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.TOP);

        errorView = tv("", 15, BAD, null);
        errorView.setGravity(Gravity.CENTER);
        errorView.setLineSpacing(dp(8), 1f);
        aiCenter.addView(errorView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // weight keeps the lights row above it measured
        aiPage.addView(aiCenter, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 历史不再有底部按钮：在 AI 页面向下滑，抽屉跟着手指走，行程就是整个抽屉高度
        // （2026-12-02 要求：去掉 历史/清空 两个按钮，下滑显示历史，抽屉里带清空）
        historyDrawer = buildHistoryDrawer();
        aiCenter.setOnTouchListener(drawerTouch);

        // ---- tab bar
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackgroundColor(0xFF0B0E11);
        FrameLayout.LayoutParams tabLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        tabLp.gravity = Gravity.BOTTOM;
        tabApps = tabButton("① 应用");
        tabAi = tabButton("② AI 对话");
        tabApps.setOnClickListener(v -> switchPage(UiHub.PAGE_APPS));
        tabAi.setOnClickListener(v -> switchPage(UiHub.PAGE_AI));
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        tabBar.addView(tabApps, tLp);
        tabBar.addView(tabAi, tLp);
        root.addView(tabBar, tabLp);

        // added last, and to the root rather than the page host: 历史 covers the whole
        // screen including the ① / ② / ③ bar (a strip of the page used to stay visible)
        FrameLayout.LayoutParams dLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        dLp.gravity = Gravity.TOP;
        root.addView(historyDrawer, dLp);
        // parked well above the screen; the real travel is only known after layout, and the
        // drag normalises the parked offset on DOWN, so a rough number here is enough
        historyDrawer.setTranslationY(-dp(1400));   // off-screen; the drag re-normalises it


        setContentView(root);
        switchPage(UiHub.PAGE_AI);
    }

    private TextView tabButton(String text) {
        TextView t = tv(text, 13, DIM, Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private View addLight(LinearLayout parent, String label) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.HORIZONTAL);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setPadding(dp(7), 0, 0, 0);
        // a drawn circle, not a glyph: text dots get clipped by font ascent/descent
        View dot = new View(this);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        g.setColor(0xFF4A5560);
        dot.setBackground(g);
        TextView lab = tv(label, 11, DIM, null);
        lab.setPadding(dp(3), 0, 0, 0);
        lab.setSingleLine(true);
        item.addView(dot, new LinearLayout.LayoutParams(dp(10), dp(10)));
        item.addView(lab);
        parent.addView(item, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return dot;
    }

    /**
     * A battery lamp after the service dots: the dot carries the state (blue while charging, green
     * above 40%, amber below that, red under 20%) and the label is the percentage.
     * ACTION_BATTERY_CHANGED is sticky, so registering is also the first reading.
     */
    private void addBatteryLight(LinearLayout parent) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.HORIZONTAL);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setPadding(dp(7), 0, 0, 0);
        batteryDot = new View(this);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        g.setColor(0xFF4A5560);
        batteryDot.setBackground(g);
        batteryLabel = tv("--%", 11, DIM, null);
        batteryLabel.setPadding(dp(3), 0, 0, 0);
        batteryLabel.setSingleLine(true);
        item.addView(batteryDot, new LinearLayout.LayoutParams(dp(10), dp(10)));
        item.addView(batteryLabel);
        parent.addView(item, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private final android.content.BroadcastReceiver batteryRx =
            new android.content.BroadcastReceiver() {
                @Override public void onReceive(android.content.Context c, Intent i) {
                    int lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                    int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                    if (lvl < 0 || scale <= 0) return;
                    int pct = Math.round(100f * lvl / scale);
                    int st = i.getIntExtra(BatteryManager.EXTRA_STATUS,
                            BatteryManager.BATTERY_STATUS_UNKNOWN);
                    boolean charging = st == BatteryManager.BATTERY_STATUS_CHARGING
                            || st == BatteryManager.BATTERY_STATUS_FULL;
                    setBattery(pct, charging);
                }
            };

    private void watchBattery() {
        if (batteryRegistered) return;
        try {
            registerReceiver(batteryRx, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            batteryRegistered = true;
        } catch (Exception e) {
            Log.w("VeyraUi", "battery receiver failed", e);
        }
    }

    private void setBattery(int pct, boolean charging) {
        if (batteryLabel == null) return;
        batteryLabel.setText(pct + "%");
        batteryLabel.setTextColor(TX);
        int color = charging ? ACCENT : (pct >= 40 ? OK : (pct >= 20 ? 0xFFE8B23A : BAD));
        android.graphics.drawable.Drawable d = batteryDot.getBackground();
        if (d instanceof android.graphics.drawable.GradientDrawable)
            ((android.graphics.drawable.GradientDrawable) d).setColor(color);
    }

    private void lightDot(View dot, boolean up, boolean bad) {
        android.graphics.drawable.Drawable d = dot.getBackground();
        if (d instanceof android.graphics.drawable.GradientDrawable)
            ((android.graphics.drawable.GradientDrawable) d)
                    .setColor(bad ? BAD : (up ? OK : 0xFF4A5560));
    }

    private LinearLayout listenViewWrap(FrameLayout parent, WaveView wave, TextView sub) {
        LinearLayout w = new LinearLayout(this);
        w.setOrientation(LinearLayout.VERTICAL);
        w.setGravity(Gravity.CENTER);
        w.setBackgroundColor(BG);
        wave.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        w.addView(wave, new LinearLayout.LayoutParams(dp(300), dp(56)));
        sub.setLineSpacing(dp(8), 1f);
        w.addView(sub, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        parent.addView(w, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        hide(w);
        return w;
    }

    private LinearLayout speakViewWrap(FrameLayout parent, WaveView wave, TextView text) {
        LinearLayout w = new LinearLayout(this);
        w.setOrientation(LinearLayout.VERTICAL);
        w.setGravity(Gravity.CENTER_HORIZONTAL);
        w.setBackgroundColor(BG);
        w.setPadding(dp(20), 0, dp(20), 0);
        wave.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        w.addView(wave, new LinearLayout.LayoutParams(dp(300), dp(40)));
        // answers are markdown (headings / lists / tables): let them scroll instead of clip
        ScrollView sc = new ScrollView(this);
        sc.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sc.addView(text, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        w.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        parent.addView(w, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        hide(w);
        return w;
    }

    private void hide(View v) { v.setVisibility(View.GONE); }
    private void show(View v) { v.setVisibility(View.VISIBLE); }

    // ---------------- pages ----------------

    private void switchPage(int p) {
        page = p;
        UiHub.cmdSetCurrentPage(p);
        hide(appsGrid);
        hide(aiPage);
        appsGrid.setTranslationX(0f);
        aiPage.setTranslationX(0f);
        slideFrom = slideTo = null;
        tabApps.setTextColor(p == UiHub.PAGE_APPS ? ACCENT : DIM);
        tabAi.setTextColor(p == UiHub.PAGE_AI ? ACCENT : DIM);
        if (p == UiHub.PAGE_APPS) show(appsGrid);
        else show(aiPage);
        if (historyDrawer != null) closeDrawer();
    }

    // ---------------- horizontal page swipe ----------------

    private View pageView(int p) {
        if (p == UiHub.PAGE_APPS) return appsGrid;
        return aiPage;
    }

    private boolean pageInRange(int p) {
        return p >= UiHub.PAGE_APPS && p <= UiHub.PAGE_AI;
    }

    /**
     * Left/right drag switches pages. It is intercepted here rather than on the pages
     * themselves: the app grid scrolls vertically and would keep the
     * gesture, so a horizontal pull has to steal the stream (with a CANCEL so the child
     * stops its own press) and drive the three pages side by side under the finger.
     */
    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        int w = pageHost != null ? pageHost.getWidth() : 0;
        switch (ev.getActionMasked()) {
            case android.view.MotionEvent.ACTION_DOWN: {
                swipeMode = SWIPE_NONE;
                swipeVel = 0f;
                swipeX = ev.getRawX();
                swipeY = ev.getRawY();
                swipeLastX = swipeX;
                swipeLastT = ev.getEventTime();
                if (pageHost != null) pageHost.getLocationOnScreen(hostLoc);
                break;
            }
            case android.view.MotionEvent.ACTION_MOVE: {
                float dx = ev.getRawX() - swipeX;
                float dy = ev.getRawY() - swipeY;
                float dt = ev.getEventTime() - swipeLastT;
                if (dt > 0) swipeVel = (ev.getRawX() - swipeLastX) / dt;
                swipeLastX = ev.getRawX();
                swipeLastT = ev.getEventTime();
                if (swipeMode == SWIPE_NONE && w > 0) {
                    boolean inHost = ev.getRawX() >= hostLoc[0] && ev.getRawX() <= hostLoc[0] + w
                            && ev.getRawY() >= hostLoc[1] && ev.getRawY() <= hostLoc[1] + pageHost.getHeight();
                    if (inHost && !drawerOpen
                            && Math.abs(dx) > dp(24) && Math.abs(dx) > Math.abs(dy) * 1.25f) {
                        swipeMode = SWIPE_SLIDE;
                        android.view.MotionEvent c = android.view.MotionEvent.obtain(ev);
                        c.setAction(android.view.MotionEvent.ACTION_CANCEL);
                        super.dispatchTouchEvent(c);
                        c.recycle();
                        beginSlide(dx);
                    } else if (Math.abs(dy) > dp(24) && Math.abs(dy) > Math.abs(dx) * 1.25f) {
                        swipeMode = SWIPE_VERTICAL;      // the page (or the drawer) owns this one
                    }
                }
                if (swipeMode == SWIPE_SLIDE) {
                    moveSlide(dx, w);
                    return true;
                }
                break;
            }
            case android.view.MotionEvent.ACTION_UP:
            case android.view.MotionEvent.ACTION_CANCEL: {
                if (swipeMode == SWIPE_SLIDE) {
                    endSlide(ev.getRawX() - swipeX, w);
                    swipeMode = SWIPE_NONE;
                    return true;
                }
                swipeMode = SWIPE_NONE;
                break;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    private void beginSlide(float dx) {
        closeDrawer();
        slideFrom = pageView(page);
        slideFrom.setTranslationX(0f);
        slideTo = null;
    }

    private void moveSlide(float dx, int w) {
        int dir = dx < 0f ? 1 : -1;
        int target = page + dir;
        float eff = pageInRange(target) ? dx : dx * 0.3f;      // rubber band past the first/last page
        slideFrom.setTranslationX(eff);
        if (pageInRange(target)) {
            slideTo = pageView(target);
            if (slideTo.getVisibility() != View.VISIBLE) show(slideTo);
            slideTo.setTranslationX(eff + dir * w);
        } else if (slideTo != null) {
            hide(slideTo);
            slideTo.setTranslationX(0f);
            slideTo = null;
        }
    }

    private void endSlide(float dx, int w) {
        if (slideFrom == null || w <= 0) return;
        float t = slideFrom.getTranslationX();
        int dir = t < 0f ? 1 : -1;
        int target = page + dir;
        boolean flick = Math.abs(t) > dp(30) && Math.abs(swipeVel) > 0.4f;
        boolean commit = pageInRange(target) && (Math.abs(t) > w * 0.28f || flick);
        if (commit) {
            View to = pageView(target);
            show(to);
            to.setTranslationX(t + dir * w);
            to.animate().translationX(0f).setDuration(170).start();
            slideFrom.animate().translationX(t - dir * w).setDuration(170)
                    .withEndAction(() -> switchPage(target)).start();
        } else {
            slideFrom.animate().translationX(0f).setDuration(170).start();
            if (slideTo != null) {
                View gone = slideTo;
                int dirBack = t < 0f ? 1 : -1;
                gone.animate().translationX(t + dirBack * w).setDuration(170)
                        .withEndAction(() -> { gone.setTranslationX(0f); hide(gone); }).start();
            }
        }
        slideTo = null;
    }

    // ---------------- app list ----------------

    private class AppItem {
        String name;
        String pkg;
        Drawable icon;
        Intent launch;
        boolean system;
    }

    private final List<AppItem> apps = new ArrayList<>();
    private AppAdapter appAdapter;

    private void loadAppsAsync() {
        appAdapter = new AppAdapter();
        appsGrid.setAdapter(appAdapter);
        appsGrid.setOnItemClickListener((parent, view, pos, id) -> {
            AppItem it = apps.get(pos);
            try {
                startActivity(it.launch);
            } catch (Exception ignored) {}
        });
        new Thread(() -> {
            PackageManager pm = getPackageManager();
            List<ApplicationInfo> list = pm.getInstalledApplications(0);
            List<AppItem> out = new ArrayList<>();
            for (ApplicationInfo info : list) {
                try {
                    Intent li = pm.getLaunchIntentForPackage(info.packageName);
                    if (li == null) continue;
                    if (info.packageName.equals(getPackageName())) continue;
                    AppItem it = new AppItem();
                    it.name = (String) pm.getApplicationLabel(info);
                    it.pkg = info.packageName;
                    it.icon = pm.getApplicationIcon(info);
                    it.launch = li;
                    it.system = (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                    out.add(it);
                } catch (Exception ignored) {}
            }
            Comparator<AppItem> bySys = (a, b) ->
                    Boolean.compare(a.system, b.system);
            Comparator<AppItem> byName = (a, b) ->
                    a.name.toLowerCase().compareTo(b.name.toLowerCase());
            out.sort(bySys.thenComparing(byName));
            final List<AppItem> res = out;
            handler.post(() -> {
                apps.clear();
                apps.addAll(res);
                appAdapter.notifyDataSetChanged();
            });
        }, "apps").start();
    }

    private class AppAdapter extends BaseAdapter {
        @Override public int getCount() { return apps.size(); }
        @Override public Object getItem(int p) { return apps.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) {
                v = new LinearLayout(MainActivity.this);
                ((LinearLayout) v).setOrientation(LinearLayout.HORIZONTAL);
                ((LinearLayout) v).setGravity(Gravity.CENTER_VERTICAL);
                int p2 = dp(8);
                ((LinearLayout) v).setPadding(p2, dp(4), p2, dp(4));
            }
            AppItem it = apps.get(pos);
            LinearLayout row = (LinearLayout) v;
            row.removeAllViews();
            ImageView iv = new ImageView(MainActivity.this);
            iv.setImageDrawable(it.icon);
            iv.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
            TextView nm = tv(it.name, 12, TX, null);
            nm.setSingleLine(true);
            nm.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams nmLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            nmLp.leftMargin = dp(10);
            row.addView(iv);
            row.addView(nm, nmLp);
            return v;
        }
    }

    // ---------------- ai state machine ----------------

    private void setAiState(AiState s) {
        aiState = s;
        hide(idleView);
        hide(thinkView);
        hide(listenWrap);
        hide(speakWrap);
        hide(errorView);
        switch (s) {
            case IDLE:
                show(idleView);
                listenWave.clear();
                speakWave.clear();
                getWindow().clearFlags(View.KEEP_SCREEN_ON);
                break;
            case LISTENING:
                show(listenWrap);
                getWindow().addFlags(View.KEEP_SCREEN_ON);
                break;
            case THINKING:
                thinkView.setText(thinkLabel());
                show(thinkView);
                getWindow().addFlags(View.KEEP_SCREEN_ON);
                break;
            case SPEAKING:
                show(speakWrap);
                getWindow().addFlags(View.KEEP_SCREEN_ON);
                break;
            case ERROR:
                show(errorView);
                break;
        }
    }

    private void showError(String msg) {
        errorView.setText(msg);
        setAiState(AiState.ERROR);
        handler.postDelayed(() -> {
            if (aiState == AiState.ERROR) setAiState(AiState.IDLE);
        }, 5000);
    }

    /** the idle hint has to describe the mode that is actually switched on - it used to
     *  advertise 「长按进入通话模式」 while one-question-one-answer was already the default */
    private String idleHint() {
        if (ConfigStore.get(this).callMode())
            return "长按 菜单键(203) 进入/退出通话模式：免按键，直接连续说\n"
                    + "通话中短按 203 = 把话说回来，先别念了\n"
                    + "长按 主键(202) 播报上一条";
        return "长按 菜单键(203) 开始说 · 之后可以松手，一直讲\n"
                + "讲到停顿自动转文字送 AI；说完再按一次 203（长短按都行）马上送\n"
                + "播报中：短按 203 打断并接着说 · 长按 主键(202) 播报上一条\n"
                + "左右滑动切换页面 · 向下滑看对话历史";
    }

    /** light read of the client states - no collect(): sampling /proc every 2 s just
     *  for three dots would be wasteful */
    private void applyStatesFromMetrics() {
        Metrics m = Metrics.get();
        lightDot(dotAsr, "up".equals(m.asrState()), "down".equals(m.asrState()));
        lightDot(dotTts, "up".equals(m.ttsState()), false);
        lightDot(dotAi, "up".equals(m.aiState()), "down".equals(m.aiState()));
    }

    // The dots used to be sampled once, before CoreService had published anything, so the
    // home screen showed four grey lamps while the web page said ASR/TTS/AI were up.
    private final Runnable lightPoll = new Runnable() {
        @Override public void run() {
            applyStatesFromMetrics();
            handler.postDelayed(this, 2000);
        }
    };

    // ---------------- UiHub.Sink ----------------

    @Override
    public void onAsrState(String s) {
        lightDot(dotAsr, "up".equals(s), "down".equals(s));
        if ("down".equals(s) && aiState == AiState.LISTENING)
            setAiState(AiState.IDLE);
        if ("down".equals(s))
            showError("ASR 服务断连，重连中…");
    }

    @Override
    public void onAsrAmplitude(int rms) {
        if (aiState == AiState.LISTENING) listenWave.push(rms);
    }

    @Override
    public void onAsrPartial(String text) {
        if (aiState == AiState.LISTENING) subtitleView.setText(text);
    }

    @Override
    public void onCallState(boolean on) {
        callOn = on;
        if (callBar != null) callBar.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on) {
            if (page != UiHub.PAGE_AI) switchPage(UiHub.PAGE_AI);
            aiPhase = null;
            setAiState(AiState.LISTENING);
        } else if (aiState == AiState.LISTENING) {
            setAiState(AiState.IDLE);
        }
    }

    @Override
    public void onAsrFinal(String text) {
        if (text == null || text.trim().isEmpty()) {
            // nothing was heard, so nothing was ever sent: the page has to come off
            // 「思考中」 (2026-12-03: a silent take is skipped by AsrLink, the empty final
            // used to be ignored while the ending gesture had already set THINKING, and the
            // AI page sat on 正在思考… forever with no request at the backend)
            if (!callOn && (aiState == AiState.LISTENING
                    || (aiState == AiState.THINKING && !askRouted)))
                showError("没听到什么（这一句没识别到内容）— 再按 203 说一次");
            askRouted = false;
            aiPhase = null;
            return;
        }
        // CoreService runs the answer; the UI moves to thinking
        aiAnswer.setLength(0);
        aiPhase = null;
        askRouted = true;
        setAiState(AiState.THINKING);
    }

    @Override
    public void onAsrCapturing(boolean on) {
        if (DBG_KEY) Log.d("VeyraKey", "asrCapturing=" + on);
        if (on) {
            if (aiState != AiState.LISTENING) setAiState(AiState.LISTENING);
        } else if (aiState == AiState.LISTENING && !callOn) {
            setAiState(AiState.IDLE);
        }
    }

    @Override
    public void onTtsState(String s) {
        ttsOn = "speaking".equals(s);
        lightDot(dotTts, ttsOn, false);
        if (!"speaking".equals(s) && aiState == AiState.SPEAKING) {
            // a call is not over just because one answer finished
            setAiState(callOn ? AiState.LISTENING : AiState.IDLE);
        }
    }

    @Override
    public void onTtsAmplitude(int rms) {
        if (aiState == AiState.SPEAKING) speakWave.push(rms);
    }

    @Override
    public void onAiStatus(String phase) {
        aiPhase = phase == null || phase.trim().isEmpty() ? null : phase.trim();
        if (aiState == AiState.THINKING) thinkView.setText(thinkLabel());
    }

    private String thinkLabel() {
        String head = askRouted ? "正在思考…" : "识别中…（还没发给 AI）";
        return aiPhase == null ? head : head + "\n" + aiPhase;
    }

    /**
     * The take was closed by hand / by the second hold: the transcript may still be on its
     * way, or there may be none at all. Never claim the AI is thinking before a request
     * actually went out, and do not leave this state hanging if no final ever arrives.
     */
    private void showWaitingForAsr() {
        askRouted = false;
        aiPhase = null;
        setAiState(AiState.THINKING);
        handler.postDelayed(() -> {
            if (aiState == AiState.THINKING && !askRouted && !callOn)
                showError("没等到识别结果：ASR 那边没回话（检查 Web 页的「语音识别」）— 再按 203 说一次");
        }, 20000);
    }

    @Override
    public void onAiToken(String delta) {
        if (page == UiHub.PAGE_AI) {
            aiAnswer.append(delta);
            setAiState(AiState.SPEAKING);
            setAnswer(aiAnswer.toString());
        }
    }

    /** Markdown answer -> TextView; a TextView can't rasterize SVG, so it is marked. */
    private void setAnswer(String md) {
        speakText.setText(Html.fromHtml(Md.toHtml(md)));
    }

    @Override
    public void onAiDone(String full) {
        askRouted = false;
        if (aiState == AiState.SPEAKING) {
            // stay until TTS finishes (onTtsState flips to idle)
        } else if (aiState == AiState.THINKING || aiState == AiState.LISTENING) {
            // no TTS (or a silent answer): a call keeps listening, a PTT turn goes back to rest
            setAiState(callOn ? AiState.LISTENING : AiState.IDLE);
        }
    }

    @Override
    public void onAiError(String message) {
        askRouted = false;
        showError("AI: " + message);
    }

    // ---------------- history drawer (pull down on the AI page) ----------------

    private View buildHistoryDrawer() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(0xFF10161D);

        // grab handle: the visible pill sits inside a wider touch strip, and that strip is
        // what drags the drawer back up
        // no top grab handle: the header row (title + 清空/收起) is draggable itself

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(14), dp(4), dp(10), dp(8));
        head.addView(tv("对话历史", 14, TX, Typeface.DEFAULT_BOLD),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        // 清空 is destructive and sits inside a drag zone: one careless tap must not be
        // able to wipe the conversation, so the first tap arms it and the second confirms
        final TextView clear = button("清空");
        final long[] armed = {0L};
        clear.setOnClickListener(v -> {
            long now = System.currentTimeMillis();
            if (now - armed[0] < 5000L) {
                armed[0] = 0L;
                clear.setText("清空");
                clear.setTextColor(TX);
                UiHub.cmdAiClearHistory();
                aiAnswer.setLength(0);
                setAiState(AiState.IDLE);
                refreshHistory();
            } else {
                armed[0] = now;
                clear.setText("确定");
                clear.setTextColor(BAD);
                handler.postDelayed(() -> {
                    if (System.currentTimeMillis() - armed[0] >= 4900L) {
                        armed[0] = 0L;
                        clear.setText("清空");
                        clear.setTextColor(TX);
                    }
                }, 5000);
            }
        });
        TextView close = button("收起");
        close.setOnClickListener(v -> closeDrawer());
        // two CJK glyphs before and after arming: the button keeps its width, so the
        // second tap lands on the same pixels (a wider 「确定?」 used to re-measure the row
        // and shove the whole header around)
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.leftMargin = dp(5);
        cLp.rightMargin = dp(5);
        clear.setPadding(dp(9), dp(8), dp(9), dp(8));
        close.setPadding(dp(9), dp(8), dp(9), dp(8));
        head.addView(clear, cLp);
        head.addView(close, cLp);
        head.setOnTouchListener(drawerTouch);
        col.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        historyText = tv("", 13, TX, null);
        historyText.setPadding(dp(14), dp(6), dp(14), dp(16));
        historyText.setLineSpacing(dp(4), 1f);
        historyText.setTextIsSelectable(true);
        ScrollView sc = new ScrollView(this);
        sc.addView(historyText, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        // bottom grip (the only one): with the drawer over the tab bar, the way back has to
        // be reachable from where the finger already is
        FrameLayout bottom = gripStrip();
        col.addView(bottom, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(30)));
        refreshHistory();
        return col;
    }

    /** a grab handle that also drags / taps the drawer away */
    private FrameLayout gripStrip() {
        FrameLayout grip = new FrameLayout(this);
        View pill = new View(this);
        android.graphics.drawable.GradientDrawable pg = new android.graphics.drawable.GradientDrawable();
        pg.setColor(0xFF39465A);
        pg.setCornerRadius(dp(3));
        pill.setBackground(pg);
        grip.addView(pill, new FrameLayout.LayoutParams(dp(56), dp(5), Gravity.CENTER));
        grip.setOnTouchListener(drawerTouch);
        return grip;
    }

    /** how far the drawer has to travel to disappear above the page host */
    private float travel() {
        int h = historyDrawer != null ? historyDrawer.getHeight() : 0;
        return (h > 0 ? h : dp(650)) + dp(12);
    }

    private void refreshHistory() {
        List<String[]> log = AiClient.staticLog();
        if (log.isEmpty()) log = AiClient.staticHistory();   // pre-transcript installs
        if (log.isEmpty()) {
            historyText.setText("（暂无对话历史）");
            return;
        }
        StringBuilder sb = new StringBuilder();
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("MM-dd HH:mm");
        for (String[] h : log) {
            String tag = h.length > 2 ? h[2] : "";
            boolean mine = h[0].equals("user");
            String who;
            if (tag.startsWith("codex@"))
                who = (mine ? "你对 Codex·" : "Codex·") + tag.substring(6) + (mine ? " 说: ": ": ");
            else if (!tag.isEmpty())
                who = (mine ? "你(" + tag + "): " : "AI(" + tag + "): ");
            else
                who = mine ? "你: " : "AI: ";
            String ts = h.length > 3 ? h[3] : "";
            if (!ts.isEmpty() && mine) {
                try {
                    who = "<font color=#6b7684>" + fmt.format(new java.util.Date(
                            Long.parseLong(ts) * 1000L)) + "</font> " + who;
                } catch (Exception ignored) {}
            }
            sb.append("<b>").append(who).append("</b>")
              .append(Md.toHtml(h[1])).append("<br><br>");
        }
        historyText.setText(Html.fromHtml(sb.toString()));
    }

    private void openDrawer() {
        refreshHistory();
        drawerOpen = true;
        historyDrawer.animate().translationY(0f).setDuration(180).start();
    }

    private void closeDrawer() {
        drawerOpen = false;
        historyDrawer.animate().translationY(-travel()).setDuration(180).start();
    }

    /**
     * One drag handler drives the drawer from both sides: pulling down anywhere on the AI
     * page brings it in, pulling the handle/header back up hides it. The drag follows the
     * finger, but opening takes a deliberate pull - a few pixels must not flip the whole
     * page over (2026-12-02: 触发距离太短). Releasing commits only past OPEN_PULL, which is
     * a third of the drawer's travel; closing stays cheap because putting it away is free.
     */
    private static final float OPEN_PULL = 0.34f;     // of the drawer travel
    private static final float CLOSE_PULL = 0.12f;
    private final View.OnTouchListener drawerTouch = (v, e) -> {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragDy = dragDx = 0f;
                dragStartY = e.getRawY();
                dragStartX = e.getRawX();
                // the parked position may still be the pre-layout guess: normalise it, or
                // the first part of the pull moves nothing at all
                dragStartTx = historyDrawer.getTranslationY();
                float t0 = travel();
                if (dragStartTx < -t0) dragStartTx = -t0;
                drawerDragging = false;
                return true;                    // consume: we need the MOVE stream to drag
            case MotionEvent.ACTION_MOVE: {
                float dy = e.getRawY() - dragStartY;
                dragDy = dy;
                dragDx = e.getRawX() - dragStartX;
                // a mostly-horizontal move is not a drawer pull
                if (!drawerDragging && (Math.abs(dy) < dp(24) || Math.abs(dy) < Math.abs(dragDx) * 1.2f))
                    return true;
                drawerDragging = true;
                float t = travel();
                float tx = dragStartTx + dy;
                if (tx > 0f) tx = 0f;
                if (tx < -t) tx = -t;
                historyDrawer.animate().cancel();
                historyDrawer.setTranslationY(tx);
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                boolean wasDrag = drawerDragging;
                drawerDragging = false;
                if (!wasDrag) {
                    // a plain tap on the page while the drawer is open puts it away
                    if (drawerOpen && v != historyDrawer) closeDrawer();
                    return true;
                }
                float t = travel();
                float pull = dragDy;
                if (drawerOpen) {
                    if (pull < -Math.max(dp(28), t * CLOSE_PULL)) closeDrawer();
                    else openDrawer();                       // not enough: snap back open
                } else {
                    if (pull > Math.max(dp(90), t * OPEN_PULL)) openDrawer();
                    else closeDrawer();                      // a shy pull bounces back
                }
                return true;
            }
        }
        return false;
    };

    // ---------------- key handling ----------------

    /** Core long/short-press logic for talk/replay keys. True = consumed. */
    private boolean handleKey(KeyEvent event) {
        int code = event.getKeyCode();
        // some presses only deliver the unmapped half (2026-12-02 log: a whole press with
        // nothing but keyCode=0/scanCode=202 -> the key looked dead), so resolve the raw
        // scan code into the same logical key the mapped half uses
        if (code == KeyEvent.KEYCODE_UNKNOWN) {
            int sc = event.getScanCode();
            if (sc == SCAN_TALK) code = KEY_TALK;
            else if (sc == SCAN_REPLAY) code = KEY_REPLAY;
        }
        boolean talk = isTalkKey(code), replay = isReplayKey(code);
        if (!talk && !replay) return false;
        if (event.getRepeatCount() > 0) return true; // swallow repeats while deciding
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            // the two halves of one press must not open two state machines: whoever came
            // first owns the gesture
            if (pendingKey != -1 && talk == isTalkKey(pendingKey) && replay == isReplayKey(pendingKey)) {
                if (DBG_KEY) Log.d("VeyraKey", "duplicate stream code=" + code
                        + " scan=" + event.getScanCode() + " pending=" + pendingKey);
                return true;
            }
            dismissKeyguardIfNeeded();
            pendingKey = code;
            longPressed = false;
            handler.removeCallbacks(longPressRunnable);
            long heldMs = event.getEventTime() - event.getDownTime();
            if (heldMs >= LONG_PRESS_MS) {
                // injected (already-held) key: the companion daemon applied the threshold,
                // so resolve it as a long press without waiting all over again
                longPressRunnable.run();
            } else {
                handler.postDelayed(longPressRunnable, LONG_PRESS_MS);
            }
            return true; // short press is resolved in-app on UP
        }
        if (event.getAction() == KeyEvent.ACTION_UP || event.getAction() == KeyEvent.ACTION_MULTIPLE) {
            if (pendingKey != code) return false;
            handler.removeCallbacks(longPressRunnable);
            pendingKey = -1;
            boolean wasLong = longPressed;
            longPressed = false;
            if (wasLong) {
                if (DBG_KEY) Log.d("VeyraKey", "up wasLong code=" + code);
                // in call mode lifting the finger must not end the turn: the mic stays open
                if (talk && !callOn && !endedTake) UiHub.cmdEndListen();
                else if (endedTake) {
                    if (DBG_KEY) Log.d("VeyraKey", "up after ending the take: nothing to release");
                } else UiHub.cmdTtsRelease();
                endedTake = false;
                // no timeout here: with silence endpointing the mic (and the LISTENING
                // state) stays live until AsrLink hears the pause - onAsrCapturing flips it
                return true;
            }
            if (DBG_KEY) Log.d("VeyraKey", "up short code=" + code);
            if (callOn && talk) {
                UiHub.cmdCallInterrupt();   // 通话中短按 = 把话说回来，先别念了
                return true;
            }
            if (talk) {
                // 短按就是想说一句话。通话模式把「长按才开麦」变成了唯一入口，于是短按之后
                // 麦克风还是静音的 - 用户对着笔说话当然「没反应」（2026-11-08 实测：按键日志
                // 只有 up short code=4 -> 切页，整段没有一条 AsrLink/AiClient）。
                switchPage(UiHub.PAGE_AI);
                if (aiState == AiState.SPEAKING || aiState == AiState.THINKING
                        || aiState == AiState.ERROR) UiHub.cmdCallInterrupt();
                if (aiState == AiState.LISTENING) {
                    // listening + a fresh tap = 「我说完了」: send now, don't wait for
                    // the silence window
                    UiHub.cmdEndListenNow();
                    showWaitingForAsr();
                    return true;
                }
                // interrupting and then listening are the same gesture: 一次短按 =
                // 「先闭嘴，然后听我说」 - stopping at the interrupt left the mic shut
                UiHub.cmdBeginListen();
                setAiState(AiState.LISTENING);
                return true;
            }
            switchPage(UiHub.PAGE_AI);
            return true;
        }
        return false;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // the UNKNOWN half auto-repeats every 50 ms while held: log it once, not per repeat
        if (DBG_KEY && (event.getRepeatCount() == 0 || event.getKeyCode() != KeyEvent.KEYCODE_UNKNOWN))
            Log.d("VeyraKey", "dispatchKeyEvent code=" + event.getKeyCode() + " action=" + event.getAction()
                    + " scan=" + event.getScanCode());
        if (handleKey(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (hasWindowFocus && rootView != null) rootView.requestFocus();
    }

    private void dismissKeyguardIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            try {
                KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
                if (km != null && km.isKeyguardLocked())
                    km.requestDismissKeyguard(this, null);
            } catch (Exception ignored) {}
        }
    }
}
