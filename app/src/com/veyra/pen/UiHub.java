package com.veyra.pen;

import android.os.Handler;
import android.os.Looper;

/**
 * Static bridge between CoreService (owns the ASR/TTS/AI clients)
 * and MainActivity (UI). Service pushes events to the Sink; the UI pushes
 * commands to the Cmd. Both sides post to the main thread.
 *
 * The old hub/gateway (WSS to hub.* with the Codex page on top of it) is gone:
 * the pen talks to the AI gateway over HTTP and to MCP servers directly.
 */
public final class UiHub {

    public static final int PAGE_APPS = 1;
    public static final int PAGE_AI = 2;

    /** UI event sink (implemented by MainActivity). */
    public interface Sink {
        void onAsrState(String s);
        void onAsrAmplitude(int rms);
        void onAsrPartial(String text);
        void onAsrFinal(String text);
        void onAsrCapturing(boolean on);

        void onTtsState(String s);
        void onTtsAmplitude(int rms);

        /** call mode on/off (the mic is open for a whole conversation) */
        void onCallState(boolean on);

        void onAiToken(String delta);
        /** what the AI turn is doing while no text is on screen yet (null = nothing to say) */
        void onAiStatus(String phase);
        void onAiDone(String full);
        void onAiError(String message);
    }

    /** UI command target (implemented by CoreService). */
    public interface Cmd {
        void setCurrentPage(int page);
        void beginListen();
        void endListen();
        /** talk key held down: open the mic and pin it open until the key comes up */
        void pttDown();
        /** the speaker says they are finished: close the mic and ship what was said */
        void endListenNow();
        /** talk key: open the mic, or - if already listening - end the take and send it */
        void listenToggle();
        void ttsHold();
        /** talk key: enter/leave call mode */
        void callToggle();
        /** cut the answer off (the user wants the floor back) */
        void callInterrupt();
        void ttsRelease();
        void aiAsk(String text);
        void aiClearHistory();
        /** read the answer the user is looking at aloud; empty text = whatever the service last heard */
        void speakLast(String text);
    }

    private static volatile Sink sink;
    private static volatile Cmd cmd;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private UiHub() {}

    public static void setSink(Sink s) { sink = s; }
    public static Sink getSink() { return sink; }
    public static void setCmd(Cmd c) { cmd = c; }

    // ---------- events: service -> UI (main thread) ----------

    public static void fireAsrState(String s)      { Sink x = sink; if (x != null) MAIN.post(() -> x.onAsrState(s)); }
    public static void fireAsrAmplitude(int r)     { Sink x = sink; if (x != null) MAIN.post(() -> x.onAsrAmplitude(r)); }
    public static void fireAsrPartial(String t)    { Sink x = sink; if (x != null) MAIN.post(() -> x.onAsrPartial(t)); }
    public static void fireAsrFinal(String t)      { Sink x = sink; if (x != null) MAIN.post(() -> x.onAsrFinal(t)); }
    public static void fireAsrCapturing(boolean on){ Sink x = sink; if (x != null) MAIN.post(() -> x.onAsrCapturing(on)); }
    public static void fireTtsState(String s)      { Sink x = sink; if (x != null) MAIN.post(() -> x.onTtsState(s)); }
    public static void fireTtsAmplitude(int r)     { Sink x = sink; if (x != null) MAIN.post(() -> x.onTtsAmplitude(r)); }
    public static void fireCallState(boolean on)   { Sink x = sink; if (x != null) MAIN.post(() -> x.onCallState(on)); }
    public static void fireAiToken(String d)       { Sink x = sink; if (x != null) MAIN.post(() -> x.onAiToken(d)); }
    public static void fireAiStatus(String p)      { Sink x = sink; if (x != null) MAIN.post(() -> x.onAiStatus(p)); }
    public static void fireAiDone(String f)        { Sink x = sink; if (x != null) MAIN.post(() -> x.onAiDone(f)); }
    public static void fireAiError(String m)       { Sink x = sink; if (x != null) MAIN.post(() -> x.onAiError(m)); }

    // ---------- commands: UI -> service ----------

    public static void cmdSetCurrentPage(int page) { Cmd c = cmd; if (c != null) MAIN.post(() -> c.setCurrentPage(page)); }
    public static void cmdBeginListen()            { Cmd c = cmd; if (c != null) MAIN.post(c::beginListen); }
    public static void cmdEndListen()              { Cmd c = cmd; if (c != null) MAIN.post(c::endListen); }
    public static void cmdPttDown()                { Cmd c = cmd; if (c != null) MAIN.post(c::pttDown); }
    public static void cmdEndListenNow()           { Cmd c = cmd; if (c != null) MAIN.post(c::endListenNow); }
    public static void cmdListenToggle()           { Cmd c = cmd; if (c != null) MAIN.post(c::listenToggle); }
    public static void cmdCallToggle()             { Cmd c = cmd; if (c != null) MAIN.post(c::callToggle); }
    public static void cmdCallInterrupt()          { Cmd c = cmd; if (c != null) MAIN.post(c::callInterrupt); }
    public static void cmdTtsHold()                { Cmd c = cmd; if (c != null) MAIN.post(c::ttsHold); }
    public static void cmdTtsRelease()             { Cmd c = cmd; if (c != null) MAIN.post(c::ttsRelease); }
    public static void cmdAiAsk(String text)       { Cmd c = cmd; if (c != null) MAIN.post(() -> c.aiAsk(text)); }
    public static void cmdAiClearHistory()         { Cmd c = cmd; if (c != null) MAIN.post(c::aiClearHistory); }
    public static void cmdSpeakLast(String text)   { Cmd c = cmd; if (c != null) MAIN.post(() -> c.speakLast(text)); }
}
