package com.veyra.pen;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

/**
 * Foreground service hosting: web server + ASR link + TTS engine + AI client
 * + gateway client. Orchestrates the voice pipeline:
 *
 *   ASR final --(AI page)-->  AiClient tokens --> sentence-bridge --> TtsEngine
 *   ASR final --(Codex page)--> draft text on screen --「发送」--> GatewayClient run
 */
public class CoreService extends android.app.Service {

    private static final String CH = "veyra_core";

    private WebServer web;
    private AsrLink asr;
    private EchoCanceler echo;
    private TtsEngine tts;
    private AiClient ai;
    private GatewayClient gw;

    private final StringBuilder aiStream = new StringBuilder();
    private boolean aiSpeaking;
    /** a generation round owns the AiClient callback from ask() until done/error */
    private volatile boolean roundActive;
    /** one web text-chat waiting for the answer of doAiAsk (the web serialises its own requests) */
    private volatile ChatWait chatWaiter;
    private static final class ChatWait {
        final java.util.concurrent.CountDownLatch latch;
        final String[] out;
        ChatWait(java.util.concurrent.CountDownLatch l, String[] o) { latch = l; out = o; }
    }
    /** when we cancelled a generation on purpose (barge-in): its Canceled error is not news */
    private volatile long bargeMs;
    // static: a CoreService restart (crash + auto restart) must not forget which
    // page the UI is on, otherwise voice output is routed to the wrong client
    private static volatile int currentPage = UiHub.PAGE_AI;
    private volatile String lastCodexText = "";
    /** the instruction that produced lastCodexText, so the pair lands in the log */
    private volatile String lastCodexPrompt = "";
    /** a web history query waiting for the hub to answer (the page is serial) */
    private volatile java.util.concurrent.CountDownLatch sessLatch;
    private volatile String sessAnswer = "";

    @Override
    public void onCreate() {
        super.onCreate();
        ConfigStore cfg = ConfigStore.get(this);

        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CH, "Veyra",
                NotificationManager.IMPORTANCE_MIN);
        nm.createNotificationChannel(ch);

        Intent i = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CH)
                .setContentTitle("Veyra 运行中")
                .setContentText("Web: " + cfg.webPort())
                .setSmallIcon(android.R.drawable.sym_def_app_icon)
                .setContentIntent(pi)
                .build();
        startForeground(1, n);

        asr = new AsrLink(this, asrCallback());
        tts = new TtsEngine(this, ttsCallback());
        echo = new EchoCanceler();
        tts.setEchoCanceler(echo);
        asr.setEcho(echo, new AsrLink.HeadSource() {
            @Override public long headFrames() { return tts.headFrames(); }
        });
        ai = new AiClient(this);
        ai.loadHistory();
        ai.loadLog();
        gw = new GatewayClient(this, gwCallback());

        UiHub.setCmd(new UiHub.Cmd() {
            @Override public void setCurrentPage(int page) { currentPage = page; }
            @Override public void beginListen() {
                if (tts.isSpeaking()) tts.stop();
                // one-question-one-answer: grabbing the talk key again interrupts the
                // answer *and* the generation behind it, then opens the mic
                dropGeneration();
                // holding the talk key again while already listening must not wipe
                // what has been said so far
                if (!asr.isCapturing()) asr.beginUtterance();
            }
            @Override public void pttDown() {
                beginListen();
                // the finger is still on the key: endpointing waits for the release
                asr.setPttHeld(true);
            }
            @Override public void listenToggle() {
                // the same hold that opens the mic closes it when the mic is already open:
                // 2026-12-02 「处于监听状态时，我长按 203 要能结束」. The decision is made on
                // the mic's real state, not on the UI's idea of it.
                if (asr.isCapturing()) {
                    Log.i("CoreService", "talk key held while listening: ending the take");
                    asr.endUtterance();
                    return;
                }
                beginListen();
                asr.setPttHeld(true);
            }
            @Override public void endListenNow() {
                // 「我说完了」: skip the silence window and send what was captured
                if (asr.isCapturing()) asr.endUtterance();
            }
            @Override public void endListen() {
                // releasing the talk key no longer ends the utterance when silence
                // endpointing is on - AsrLink closes the mic once the speaker pauses
                asr.releasePtt();
            }
            @Override public void ttsHold() {
                if (asr.isCapturing()) { asr.endUtterance(); return; }  // 正在听：不等静音，直接收尾
                if (tts.isSpeaking()) {                                 // 再按一次 = 打断
                    dropGeneration();
                    tts.stop();
                }
                else tts.replay();                                      // 否则重播上次回答
            }
            /** Letting go of the replay key keeps the answer playing; only another press stops it. */
            @Override public void ttsRelease() { }
            @Override public void callToggle() {
                boolean on = !asr.isCallMode();
                if (on && ConfigStore.get(CoreService.this).asrBase().isEmpty()) {
                    Log.i("CoreService", "call mode refused: ASR not configured");
                    return;
                }
                if (on) {
                    if (tts.isSpeaking()) tts.stop();
                    currentPage = UiHub.PAGE_AI;      // a call is always a conversation with the AI
                    asr.startCall();
                } else {
                    // hanging up also drops whatever was still being generated or read out
                    bargeMs = System.currentTimeMillis();
                    if (aiSpeaking) aiSpeaking = false;
                    aiStream.setLength(0);
                    ai.cancel();
                    if (tts.isSpeaking()) tts.stop();
                    asr.stopCall();
                }
                UiHub.fireCallState(asr.isCallMode());
            }
            @Override public void callInterrupt() {
                if (asr.isCallMode()) { onCallBarge(); return; }
                if (tts.isSpeaking()) tts.stop();
                // outside a call "打断" has to stop the generation too, not just the speaker -
                // otherwise the pen goes quiet while the answer keeps streaming in the background
                if (aiSpeaking) {
                    bargeMs = System.currentTimeMillis();
                    aiSpeaking = false;
                    aiStream.setLength(0);
                    ai.cancel();
                }
            }
            @Override public void aiAsk(String text) { doAiAsk(text); }
            @Override public void aiClearHistory() {
                ai.clearHistory();
            }
            @Override public void gwRun(String text) {
                if (!gw.isUp()) {
                    UiHub.fireGwError("Gateway 未连接");
                    return;
                }
                lastCodexPrompt = text;
                aiStream.setLength(0);
                gw.run(text);
            }
            @Override public void gwSessions()         { gw.requestSessions(30); }
            @Override public void gwSession(String k, int skip) { gw.requestSession(k, skip); }
            @Override public void gwSessionOp(String action, String k) {
                gw.requestSessionOp(action, k);
            }
            @Override public void gwPin(String id)     { hubCall("/api/pin", id); }
            @Override public void gwReject(String id)  { hubCall("/api/pending_reject", id); }
            @Override public void gwUnpin(String id)   { hubCall("/api/unpin", id); }
            @Override public void gwApprove(String id) { gw.approve(id); }
            @Override public void gwDeny(String id)    { gw.deny(id); }
            @Override public void gwStop()            { gw.stop(); }
            @Override public void gwReset()           { gw.reset(); }
            @Override public void gwSelect(String agent) {
                gw.selectAgent(agent);
            }
            @Override public void gwReplay(String text) {
                // a second press cuts the speaker off, like the physical replay key
                if (tts.isSpeaking()) { dropGeneration(); tts.stop(); return; }
                // the screen knows which answer is on it, so the button says out loud
                // exactly that text - not whatever this service happens to remember
                String t = text == null ? "" : text.trim();
                if (t.isEmpty()) t = lastCodexText == null ? "" : lastCodexText.trim();
                if (!t.isEmpty()) tts.speak(t);
                // nothing to read out: fall back to the last thing that was spoken at all
                else tts.replay();
            }
        });

        web = new WebServer(this, this::onConfigSaved);
        web.setAi(ai);
        web.setTts(tts);
        web.setAsr(asr);
        web.setCore(this);
        if (web.start(cfg.webPort())) Log.i("CoreService", "web started");

        asr.refresh();
        gw.refresh();
        ai.refresh();
        tts.refresh();
        ai.warmupMcp();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        UiHub.setCmd(null);
        if (asr != null) asr.destroy();
        if (tts != null) tts.destroy();
        if (ai != null) ai.cancel();
        if (gw != null) gw.destroy();
        if (web != null) web.stop();
        super.onDestroy();
    }

    // ---------------- config ----------------

    private static String abbrev(String s) {
        return s.length() <= 40 ? s : s.substring(0, 40) + "...";
    }

    private void onConfigSaved() {
        ConfigStore cfg = ConfigStore.get(this);
        int p = cfg.webPort();
        if (p != web.getPort()) {
            web.stop();
            if (!web.start(p)) Log.w("CoreService", "web port switch failed");
        }
        asr.refresh();
        gw.refresh();
        ai.refresh();
        tts.refresh();
        ai.warmupMcp();
    }

    // ---------------- ASR ----------------

    private AsrLink.Callback asrCallback() {
        return new AsrLink.Callback() {
            @Override public void onState(String s)     { UiHub.fireAsrState(s); }
            @Override public void onAmplitude(int rms)  { UiHub.fireAsrAmplitude(rms); }
            @Override public void onPartial(String t)   { UiHub.fireAsrPartial(t); }
            @Override public void onLatency(long ms)    { }
            @Override public void onCapturing(boolean on) { UiHub.fireAsrCapturing(on); }
            @Override public void onBargeIn()           { onCallBarge(); }
            @Override public void onCallIdle() {
                asr.stopCall();
                UiHub.fireCallState(false);
                UiHub.fireAiStatus(null);
            }
            @Override public void onFinal(String t)     {
                UiHub.fireAsrFinal(t);
                if (t == null || t.trim().isEmpty()) return;
                String txt = t.trim();
                Log.d("CoreService", "asr final -> page=" + currentPage
                        + " codex=" + (currentPage == UiHub.PAGE_CODEX)
                        + " gwUp=" + gw.isUp() + " text=" + abbrev(txt));
                if (currentPage == UiHub.PAGE_CODEX) {
                    // the Codex page keeps the words as on-screen text; the user
                    // reads them and presses 「发送」 before anything runs there
                    Log.d("CoreService", "asr final on codex page: held as draft text");
                } else doAiAsk(txt);
            }
        };
    }

    // ---------------- AI + TTS bridge ----------------

    /**
     * Text conversation started from the Web page: same pipeline as an ASR final
     * (history + MCP + pen screen), but typed - so the pen keeps working when there
     * is no local ASR/TTS service. Blocks until the round is over; DeepSeek-style
     * gateways answer in one non-streamed JSON body anyway.
     */
    public String chatSync(String text, long timeoutMs) {
        if (ConfigStore.get(this).aiBase().isEmpty())
            return "ERR:AI 未配置：请在 Web 页填写 AI 服务地址";
        final String[] out = new String[1];
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        chatWaiter = new ChatWait(latch, out);
        doAiAsk(text);
        try {
            if (!latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS))
                return "ERR:AI 响应超时";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "ERR:等待被中断";
        } finally {
            chatWaiter = null;
        }
        return out[0] == null ? "ERR:AI 没有返回内容" : out[0];
    }

    private void resolveChat(String answer, String error) {
        ChatWait w = chatWaiter;
        if (w == null) return;
        w.out[0] = error != null ? "ERR:" + error : (answer != null ? answer : "");
        w.latch.countDown();
    }

    /**
     * The user spoke again / cut the speaker: stop the answer that is still being
     * generated. bargeMs mutes its Canceled error, the round flags are reset here so
     * a fresh ask() cannot be confused by the dying round's callbacks.
     */
    private void dropGeneration() {
        if (!roundActive) return;
        bargeMs = System.currentTimeMillis();
        aiSpeaking = false;
        aiStream.setLength(0);
        ai.cancel();
    }

    private void doAiAsk(final String text) {
        // a web chat waits for its answer; a spoken turn does not
        ai.tagNextTurn(chatWaiter != null ? "网页" : "语音");
        aiStream.setLength(0);
        aiSpeaking = false;
        roundActive = true;
        ai.ask(text, new AiClient.Callback() {
            @Override
            public void onToken(String delta) {
                if (delta == null) return;
                aiStream.append(delta);
                if (ConfigStore.get(CoreService.this).autoTts() && !aiSpeaking) {
                    aiSpeaking = true;
                    tts.beginStream();
                }
                // carve completed sentences into TTS
                StringBuilder buf = new StringBuilder();
                int start = 0;
                int n = aiStream.length();
                for (int i = 0; i < n; i++) {
                    char c = aiStream.charAt(i);
                    boolean boundary = (c == '。' || c == '！' || c == '？' || c == '；'
                            || c == '.' || c == '!' || c == '?' || c == '\n');
                    if (boundary && i - start >= 4) {
                        buf.append(aiStream, start, i + 1);
                        start = i + 1;
                    }
                }
                if (buf.length() > 0) {
                    // keep un-emitted tail
                    int unemitted = n - start;
                    aiStream.delete(0, n - unemitted);
                    for (String s : TtsEngine.takeSentences(buf)) {
                        if (!s.isEmpty()) tts.appendStream(s);
                    }
                }
                UiHub.fireAiToken(delta);
            }

            @Override
            public void onDone(String full) {
                roundActive = false;
                if (aiSpeaking) {
                    if (aiStream.length() > 0) {
                        tts.appendStream(aiStream.toString());
                        aiStream.setLength(0);
                    }
                    tts.endStream();
                }
                resolveChat(full, null);
                UiHub.fireAiDone(full);
            }

            @Override
            public void onError(String message) {
                roundActive = false;
                if (System.currentTimeMillis() - bargeMs < 2000) {
                    Log.i("CoreService", "ask cancelled by barge-in: " + abbrev(message));
                    aiStream.setLength(0);
                    aiSpeaking = false;
                    resolveChat(null, "回答被语音打断");
                    return;
                }
                if (aiSpeaking) {
                    tts.stop();
                    aiSpeaking = false;
                }
                aiStream.setLength(0);
                resolveChat(null, message);
                UiHub.fireAiError(message);
            }
        });
    }

    /**
     * Call mode: the user talked over the answer. Give them the floor - stop the speaker,
     * drop the generation, and keep listening. What was already said stays in the history,
     * which is exactly how an interrupted phone call works.
     */
    private void onCallBarge() {
        bargeMs = System.currentTimeMillis();
        aiStream.setLength(0);
        if (aiSpeaking) {
            aiSpeaking = false;
            tts.stop();
        } else if (tts.isSpeaking()) {
            tts.stop();
        }
        ai.cancel();
        UiHub.fireAiStatus("说吧，我在听…");
    }

    // ---------------- TTS ----------------

    private TtsEngine.Callback ttsCallback() {
        return new TtsEngine.Callback() {
            @Override public void onState(String s) {
                // the ASR side needs to know the speaker is busy: barge-in then needs a
                // bigger margin, and the noise floor must not follow the AI's own voice
                asr.setSpeakerBusy("speaking".equals(s));
                UiHub.fireTtsState(s);
            }
            @Override public void onAmplitude(int rms) { UiHub.fireTtsAmplitude(rms); }
            @Override public void onFirstChunk(long ms) { }
        };
    }

    // ---------------- gateway ----------------

    private GatewayClient.Callback gwCallback() {
        return new GatewayClient.Callback() {
            @Override public void onState(String s)      { }
            @Override public void onHello(String c, String m) { UiHub.fireGwHello(c, m); }
            @Override public void onGwState(String s)    { UiHub.fireGwState(s); }
            @Override public void onChunk(String k, String t) { UiHub.fireGwChunk(k, t); }
            @Override public void onApproval(String id, String p) {
                UiHub.fireGwApproval(id, p);
            }
            @Override public void onFinal(String text) {
                if (text != null) lastCodexText = text;
                // codex keeps its own history on the machine (Codex page); the AI
                // transcript on page 2 stays what the assistant said
                UiHub.fireGwFinal(text);
                if (ConfigStore.get(CoreService.this).autoTts()
                        && text != null && !text.trim().isEmpty()) {
                    tts.speak(text.trim());
                }
            }
            @Override public void onError(String m)     { UiHub.fireGwError(m); releaseSess(m); }
            @Override public void onSessionOp(org.json.JSONObject r) {
                UiHub.fireGwSessionOp(r);
                answerSess(r.toString());
            }
            @Override public void onSessions(org.json.JSONArray a, int ghosts,
                                             int pruned) {
                UiHub.fireGwSessions(a, ghosts, pruned);
                String json;
                try {
                    json = new org.json.JSONObject().put("ok", true)
                            .put("sessions", a)
                            .put("ghosts", ghosts).put("pruned", pruned).toString();
                } catch (Exception e) {
                    json = "{}";
                }
                answerSess(json);
            }
            @Override public void onSession(org.json.JSONObject o) {
                UiHub.fireGwSession(o);
                String json;
                try {
                    json = o.length() == 0
                            ? new org.json.JSONObject().put("ok", false)
                                    .put("error", "读不到这个会话").toString()
                            : new org.json.JSONObject().put("ok", true)
                                    .put("session", o).toString();
                } catch (Exception e) {
                    json = "{}";
                }
                answerSess(json);
            }
            @Override public void onAgents(org.json.JSONArray a, String routed,
                                          org.json.JSONArray pd) {
                UiHub.fireGwAgents(a, routed, pd);
            }
        };
    }

    private void gwRun(String text) {
        if (!gw.isUp()) {
            UiHub.fireGwError("Gateway 未连接");
            return;
        }
        aiStream.setLength(0);
        lastCodexPrompt = text;
        gw.run(text);
    }

    /** approve / revoke a hub machine through the hub's own HTTP API */
    private void hubCall(String api, String agentId) {
        if (agentId == null || agentId.isEmpty()) return;
        new Thread(() -> {
            String enc;
            try { enc = java.net.URLEncoder.encode(agentId, "utf-8"); }
            catch (Exception e) { enc = agentId; }
            String body = gw.hubApi(api + "?agent_id=" + enc);
            Log.i("CoreService", "hubCall " + api + " " + agentId + " -> " + body);
            boolean ok;
            try {
                ok = new org.json.JSONObject(body).optBoolean("ok");
            } catch (Exception e) {
                ok = false;
            }
            if (ok) {
                if (api.equals("/api/pin"))
                    UiHub.fireGwState("已批准，机器 ~12s 内接入");
            } else {
                UiHub.fireGwError("Hub 操作失败：" + body);
            }
        }, "hubapi").start();
    }

    /** the hub fleet as the WS last reported it, for the web page */
    public String hubFleetJson() {
        try {
            return new org.json.JSONObject()
                    .put("agents", gw.fleet())
                    .put("pending", gw.pendingFleet())
                    .put("agent", gw.agentName())
                    .put("up", gw.isUp()).toString();
        } catch (Exception e) {
            return "{\"agents\":[],\"pending\":[]}";
        }
    }

    /** passthrough for the web page: GET the hub API (/api/agents, /api/pin ...) */
    public String hubApi(String pathAndQuery) { return gw.hubApi(pathAndQuery); }

    /** the machine this pen is routed to, as the hub last told us */
    public String hubAgentName() { return gw.agentName(); }

    /** re-read the hub fleet so the web page cannot show a list older than its click */
    public void hubRefreshFleet() { gw.refreshFleet(); }

    /** route this pen (and its later runs) to one machine of the hub fleet */
    public void hubSelect(String agent) { gw.selectAgent(agent); }

    /**
     * POST /api/codex/sessions: the codex conversations already on the routed
     * machine. Blocks briefly for the hub's reply -- the page asks, the answer is a
     * filesystem read on that machine, nothing is executed.
     */
    public String webSessions() { return webAskHistory(true, 0); }

    /**
     * POST /api/codex/archive | /api/codex/delete {key}: the machine does it to its
     * own session files; this waits for its confirmation so the page can be honest.
     */
    public String webSessionOp(String action, String key) {
        if (key == null || key.isEmpty()) return errJson("缺 key");
        sessLatchOp = action;
        return webAskOp(action, key);
    }

    private volatile String sessLatchOp = "";

    private String errJson(String msg) {
        try {
            return new org.json.JSONObject().put("ok", false).put("error", msg).toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    private String webAskOp(String action, String key) {
        if (!gw.isUp()) return errJson("Hub 未连接");
        sessAnswer = "";
        java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
        sessLatch = l;
        gw.requestSessionOp(action, key);
        try {
            if (!l.await(10000, java.util.concurrent.TimeUnit.MILLISECONDS))
                return errJson("等待机器响应超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return errJson("等待被中断");
        } finally {
            sessLatch = null;
        }
        return sessAnswer.isEmpty() ? errJson("没有返回") : sessAnswer;
    }

    /**
     * POST /api/codex/session {key, skip}: open one of them, or pull the next window
     * of an already open conversation (skip = how many items the page has rendered).
     */
    public String webSession(String key, int skip) {
        if (key == null || key.isEmpty()) return "{\"ok\":false,\"error\":\"缺 key\"}";
        sessPendingKey = key;
        sessPendingSkip = skip;          // -1 = the last window (read a chat from the end)
        return webAskHistory(false, 0);
    }

    public String webSession(String key) { return webSession(key, 0); }

    private volatile String sessPendingKey = "";
    private volatile int sessPendingSkip = 0;

    private String webAskHistory(boolean list, int unused) {
        if (!gw.isUp()) return "{\"ok\":false,\"error\":\"Hub 未连接\"}";
        sessAnswer = "";
        java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
        sessLatch = l;
        if (list) gw.requestSessions(40);
        else gw.requestSession(sessPendingKey, sessPendingSkip);
        try {
            if (!l.await(10000, java.util.concurrent.TimeUnit.MILLISECONDS))
                return "{\"ok\":false,\"error\":\"等待机器响应超时\"}";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "{\"ok\":false,\"error\":\"等待被中断\"}";
        } finally {
            sessLatch = null;
        }
        return sessAnswer.isEmpty() ? "{\"ok\":false,\"error\":\"没有返回\"}" : sessAnswer;
    }

    private void answerSess(String json) {
        sessAnswer = json;
        java.util.concurrent.CountDownLatch l = sessLatch;
        if (l != null) l.countDown();
    }

    private void releaseSess(String error) {
        java.util.concurrent.CountDownLatch l = sessLatch;
        if (l == null) return;
        try {
            sessAnswer = new org.json.JSONObject().put("ok", false)
                    .put("error", error == null ? "失败" : error).toString();
        } catch (Exception e) {
            sessAnswer = "{\"ok\":false,\"error\":\"失败\"}";
        }
        l.countDown();
    }
}
