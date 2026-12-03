package com.veyra.pen;

import android.os.Handler;
import android.os.Looper;

/**
 * Static bridge between CoreService (owns the ASR/TTS/AI/gateway clients)
 * and MainActivity (UI). Service pushes events to the Sink; the UI pushes
 * commands to the Cmd. Both sides post to the main thread.
 */
public final class UiHub {

    public static final int PAGE_APPS = 1;
    public static final int PAGE_AI = 2;
    public static final int PAGE_CODEX = 3;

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

        void onGwState(String s);
        void onGwHello(String codex, String mode);
        void onGwChunk(String kind, String text);
        void onGwApproval(String id, String prompt);
        void onGwFinal(String text);
        void onGwError(String message);
        /** the hub's codex fleet changed (join/leave/busy); `pending` are machines
         *  that dialed with the right token but still need approval */
        void onGwAgents(org.json.JSONArray agents, String routed, org.json.JSONArray pending);
        /** the routed machine's codex conversation list / one opened conversation */
        void onGwSessions(org.json.JSONArray sessions, int ghosts, int pruned);
        void onGwSession(org.json.JSONObject session);
        /** archive / delete finished on the machine */
        void onGwSessionOp(org.json.JSONObject result);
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
        void gwRun(String text);
        void gwApprove(String id);
        void gwDeny(String id);
        void gwStop();
        void gwReset();
        /** read the answer the user is looking at aloud; empty text = whatever the service last heard */
        void gwReplay(String text);
        /** drive a specific codex machine of the hub's fleet */
        void gwSelect(String agent);
        /** the codex conversations already on the routed machine */
        void gwSessions();
        void gwSession(String key, int skip);
        /** archive / delete one of that machine's codex conversations */
        void gwSessionOp(String action, String key);
        /** let a pending machine join the hub fleet / send it away again */
        void gwPin(String agentId);
        void gwReject(String agentId);
        void gwUnpin(String agentId);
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
    public static void fireAsrAmplitude(int rms)   { Sink x = sink; if (x != null) MAIN.post(() -> x.onAsrAmplitude(rms)); }
    public static void fireAsrPartial(String t)    { Sink x = sink; if (x != null) MAIN.post(() -> x.onAsrPartial(t)); }
    public static void fireAsrFinal(String t)      { Sink x = sink; if (x != null) MAIN.post(() -> x.onAsrFinal(t)); }
    public static void fireAsrCapturing(boolean on) { Sink x = sink; if (x != null) MAIN.post(() -> x.onAsrCapturing(on)); }

    public static void fireTtsState(String s)      { Sink x = sink; if (x != null) MAIN.post(() -> x.onTtsState(s)); }
    public static void fireTtsAmplitude(int rms)   { Sink x = sink; if (x != null) MAIN.post(() -> x.onTtsAmplitude(rms)); }

    public static void fireCallState(boolean on)   { Sink x = sink; if (x != null) MAIN.post(() -> x.onCallState(on)); }

    public static void fireAiToken(String d)       { Sink x = sink; if (x != null) MAIN.post(() -> x.onAiToken(d)); }
    public static void fireAiStatus(String phase)  { Sink x = sink; if (x != null) MAIN.post(() -> x.onAiStatus(phase)); }
    public static void fireAiDone(String t)        { Sink x = sink; if (x != null) MAIN.post(() -> x.onAiDone(t)); }
    public static void fireAiError(String m)       { Sink x = sink; if (x != null) MAIN.post(() -> x.onAiError(m)); }

    public static void fireGwState(String s)       { Sink x = sink; if (x != null) MAIN.post(() -> x.onGwState(s)); }
    public static void fireGwHello(String c, String m) {
        android.util.Log.d("VeyraGw", "fireGwHello sink=" + (sink == null ? "NULL" : sink.getClass().getSimpleName()) + " codex=" + c + " mode=" + m);
        Sink x = sink; if (x != null) MAIN.post(() -> x.onGwHello(c, m));
    }
    public static void fireGwChunk(String k, String t) { Sink x = sink; if (x != null) MAIN.post(() -> x.onGwChunk(k, t)); }
    public static void fireGwApproval(String id, String p) { Sink x = sink; if (x != null) MAIN.post(() -> x.onGwApproval(id, p)); }
    public static void fireGwFinal(String t)       { Sink x = sink; if (x != null) MAIN.post(() -> x.onGwFinal(t)); }
    public static void fireGwError(String m)       { Sink x = sink; if (x != null) MAIN.post(() -> x.onGwError(m)); }
    public static void fireGwAgents(org.json.JSONArray a, String routed, org.json.JSONArray pd) {
        Sink x = sink; if (x != null) MAIN.post(() -> x.onGwAgents(a, routed, pd));
    }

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
    public static void cmdGwRun(String text)       { Cmd c = cmd; if (c != null) MAIN.post(() -> c.gwRun(text)); }
    public static void cmdGwApprove(String id)     { Cmd c = cmd; if (c != null) MAIN.post(() -> c.gwApprove(id)); }
    public static void cmdGwDeny(String id)        { Cmd c = cmd; if (c != null) MAIN.post(() -> c.gwDeny(id)); }
    public static void cmdGwStop()                 { Cmd c = cmd; if (c != null) MAIN.post(c::gwStop); }
    public static void cmdGwReset()                { Cmd c = cmd; if (c != null) MAIN.post(c::gwReset); }
    public static void cmdGwReplay(String text)         { Cmd c = cmd; if (c != null) MAIN.post(() -> c.gwReplay(text)); }
    public static void cmdGwSelect(String a)       { Cmd c = cmd; if (c != null) MAIN.post(() -> c.gwSelect(a)); }
    public static void fireGwSessions(org.json.JSONArray a, int ghosts, int pruned) {
        Sink x = sink; if (x != null) MAIN.post(() -> x.onGwSessions(a, ghosts, pruned));
    }
    public static void fireGwSession(org.json.JSONObject o) {
        Sink x = sink; if (x != null) MAIN.post(() -> x.onGwSession(o));
    }
    public static void cmdGwSessions()             { Cmd c = cmd; if (c != null) MAIN.post(c::gwSessions); }
    public static void cmdGwSession(String k)      { cmdGwSession(k, 0); }
    public static void cmdGwSession(String k, int skip) {
        Cmd c = cmd; if (c != null) MAIN.post(() -> c.gwSession(k, skip));
    }
    public static void cmdGwSessionOp(String a, String k) {
        Cmd c = cmd; if (c != null) MAIN.post(() -> c.gwSessionOp(a, k));
    }
    public static void fireGwSessionOp(org.json.JSONObject r) {
        Sink x = sink; if (x != null) MAIN.post(() -> x.onGwSessionOp(r));
    }
    public static void cmdGwPin(String id)         { Cmd c = cmd; if (c != null) MAIN.post(() -> c.gwPin(id)); }
    public static void cmdGwReject(String id)      { Cmd c = cmd; if (c != null) MAIN.post(() -> c.gwReject(id)); }
    public static void cmdGwUnpin(String id)       { Cmd c = cmd; if (c != null) MAIN.post(() -> c.gwUnpin(id)); }
}
