package com.veyra.pen;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

/**
 * Foreground service hosting: web server + ASR link + TTS engine + AI client.
 * Orchestrates the voice pipeline:
 *
 *   ASR final -->  AiClient tokens (history + MCP tools) --> sentence bridge --> TtsEngine
 *
 * The hub/gateway WSS client and the Codex page it drove are gone (2026-12-16):
 * the pen only speaks to the AI gateway over HTTP and to MCP servers.
 */
public class CoreService extends android.app.Service {

    private static final String CH = "veyra_core";

    private WebServer web;
    private AsrLink asr;
    private EchoCanceler echo;
    private TtsEngine tts;
    private AiClient ai;

    private final StringBuilder aiStream = new StringBuilder();
    private boolean aiSpeaking;
    /** the streamed answer turned into inline tool-call markup: stop reading it out */
    private boolean streamMarked;
    /** characters already handed to the streaming TTS this round */
    private int streamSpokeChars;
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
        ai.setFiller(this::speakFiller);
        ai.loadHistory();
        ai.loadLog();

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
            @Override public void speakLast(String text) {
                // a second press cuts the speaker off, like the physical replay key
                if (tts.isSpeaking()) { dropGeneration(); tts.stop(); return; }
                // the screen knows which answer is on it, so the button says out loud
                // exactly that text - not whatever this service happens to remember
                String t = text == null ? "" : text.trim();
                if (!t.isEmpty()) tts.speak(t);
                // nothing to read out: fall back to the last thing that was spoken at all
                else tts.replay();
            }
        });

        // the long-term memory is read once up front so identity questions cost zero MCP rounds
        new Thread(() -> MemoryPrefetch.refresh(this), "mem-prefetch").start();
        web = new WebServer(this, this::onConfigSaved);
        web.setAi(ai);
        web.setTts(tts);
        web.setAsr(asr);
        web.setCore(this);
        if (web.start(cfg.webPort())) Log.i("CoreService", "web started");

        asr.refresh();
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
        if (web != null) web.stop();
        super.onDestroy();
    }

    // ---------------- config ----------------

    private static String abbrev(String s) {
        return s.length() <= 40 ? s : s.substring(0, 40) + "...";
    }

    /**
     * A short spoken line while a tool round runs: a turn that touches MCP needs 10-20 s and the
     * answer text only exists after the last round, so without this the pen stays silent the whole
     * time and reads as broken. Chosen from the tools being called, never repeated back-to-back,
     * and deliberately short - the answer stream replaces the queue as soon as it starts.
     */
    private volatile String lastFiller;
    private void speakFiller(java.util.List<String> tools, int depth) {
        ConfigStore cfg = ConfigStore.get(this);
        if (!cfg.aiFillers() || !cfg.autoTts() || cfg.ttsBase().isEmpty()) return;
        if (aiSpeaking || tts.isSpeaking()) return;          // something is already being said
        final String line = Fillers.pick(tools, depth, lastFiller);
        lastFiller = line;
        Log.i("CoreService", "filler (round " + depth + ", " + tools + "): " + line);
        UiHub.fireAiStatus(line);   // fireAiStatus is thread-safe (AiClient calls it off the main thread too)
        tts.speak(line);
    }

    private void onConfigSaved() {
        ConfigStore cfg = ConfigStore.get(this);
        int p = cfg.webPort();
        if (p != web.getPort()) {
            web.stop();
            if (!web.start(p)) Log.w("CoreService", "web port switch failed");
        }
        asr.refresh();
        ai.refresh();
        tts.refresh();
        ai.warmupMcp();
        MemoryPrefetch.invalidate();              // servers / tokens may have just changed
        new Thread(() -> MemoryPrefetch.refresh(this), "mem-prefetch").start();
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
                Log.d("CoreService", "asr final -> page=" + currentPage + " text=" + abbrev(txt));
                doAiAsk(txt);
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
        streamMarked = false;
        streamSpokeChars = 0;
        roundActive = true;
        ai.ask(text, new AiClient.Callback() {
            @Override
            public void onToken(String delta) {
                if (delta == null) return;
                aiStream.append(delta);
                if (!streamMarked) {
                    int at = AiClient.callMarkupIndex(aiStream.toString());
                    if (at >= 0) {
                        // keep whatever prose came before the tag, drop the tag and the rest
                        if (at > 0) {
                            String keep = aiStream.substring(0, at);
                            aiStream.setLength(0);
                            aiStream.append(keep);
                        } else aiStream.setLength(0);
                        streamMarked = true;
                        Log.i("CoreService", "answer went into inline tool-call markup:"
                                + " not speaking the rest of this round");
                    }
                }
                if (ConfigStore.get(CoreService.this).autoTts() && !aiSpeaking) {
                    aiSpeaking = true;
                    tts.beginStream();
                }
                // carve completed sentences into TTS
                StringBuilder buf = new StringBuilder();
                int start = 0;
                int n = aiStream.length();
                for (int i = 0; i < n; i++) {
                    // same rule as TtsEngine: a dot between digits is a decimal point, and cutting
                    // there is exactly what made "3.5度" come out as two separate utterances
                    if (TtsEngine.boundary(aiStream, i) && i - start >= 4) {
                        buf.append(aiStream, start, i + 1);
                        start = i + 1;
                    }
                }
                if (buf.length() > 0) {
                    // keep un-emitted tail
                    int unemitted = n - start;
                    aiStream.delete(0, n - unemitted);
                    for (String s : TtsEngine.takeSentences(buf)) {
                        if (!s.isEmpty() && !streamMarked) {
                            streamSpokeChars += s.length();
                            tts.appendStream(s);
                        }
                    }
                }
                UiHub.fireAiToken(delta);
            }

            @Override
            public void onDone(String full) {
                roundActive = false;
                if (aiSpeaking) {
                    if (aiStream.length() > 0 && !streamMarked) {
                        streamSpokeChars += aiStream.length();
                        tts.appendStream(aiStream.toString());
                    }
                    aiStream.setLength(0);
                    tts.endStream();
                }
                // the whole round was markup (AiClient replaces it with an honest sentence):
                // saying nothing would feel like the pen froze, so read that final text out
                if (streamSpokeChars == 0 && ConfigStore.get(CoreService.this).autoTts()
                        && full != null && !full.trim().isEmpty())
                    tts.speak(full.trim());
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
                streamMarked = false;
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
}
