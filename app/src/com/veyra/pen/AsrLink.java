package com.veyra.pen;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * Persistent ASR link: keeps one WS open to {asrBase}/ws/asr for the whole
 * service lifetime (auto-reconnect, exponential backoff). Voice input is
 * armed by begin/endUtterance; audio is 16k mono s16le, 200ms frames.
 */
public class AsrLink {

    public interface Callback {
        void onState(String state);                 // idle|connecting|up|down
        void onAmplitude(int rms);                  // capture level, UI waveform
        void onPartial(String text);                // live subtitle
        void onFinal(String text);                  // final utterance text
        void onLatency(long ms);                    // press -> first partial
        void onCapturing(boolean on);               // mic actually streaming (drives the LISTENING UI)
        /** call mode: the user cut in while the speaker was busy (stop TTS / cancel AI) */
        void onBargeIn();
        /** call mode went silent for too long: hang up and give the mic (and battery) back */
        void onCallIdle();
    }

    private static final int RATE = 16000;
    private static final int FRAME = RATE / 5;      // 200ms
    private static final int FRAME_MS = 200;
    /** endpointing guards: never listen forever, never listen to an empty room forever */
    // the long-press release opens a hands-free window, so "getting comfortable before
    // speaking" must not cost the turn (2026-12-02: 长按后松手就一直讲，直到说完)
    private static final int MAX_UTTER_MS = 30000;
    private static final int EMPTY_GIVEUP_MS = 8000;

    private final Context ctx;
    private final Callback cb;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor();

    private final OkHttpClient http = new OkHttpClient.Builder().dns(VeyraDns.get())
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build();
    // OpenAI-compatible HTTP ASR (the no-GPU path): one POST per utterance / call turn
    private final OkHttpClient httpx = new OkHttpClient.Builder().dns(VeyraDns.get())
            .connectTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build();
    private static final okhttp3.MediaType WAV_MT = okhttp3.MediaType.parse("audio/wav");
    private final Object hlock = new Object();
    private java.io.ByteArrayOutputStream hbuf;      // PCM accumulated for the open turn
    private volatile boolean capHttp;               // transport captured when the mic opened

    private volatile String state = "idle";         // idle|connecting|up|down
    private volatile WebSocket ws;
    private volatile boolean wsOpen;
    private volatile long backoffMs = 1000;
    /** the endpoint the current socket (or the pending handshake) belongs to */
    private volatile String connectedBase = "";

    private AudioRecord rec;
    /** ALSA capture straight from the codec (see MicBridge); null when using AudioRecord */
    private java.io.FileInputStream alsa;
    private boolean useAlsa;
    /** silent output stream + mixer route assert, only meaningful on the AudioRecord path */
    private final MicWarmTrack warm = new MicWarmTrack();
    private EchoCanceler ec;
    private HeadSource head;
    private Object[] hwEffects;
    private Thread captureThread;
    private volatile boolean capturing;
    private volatile long utterStartMs;
    private volatile boolean gotPartial;
    private volatile boolean gotFinal;
    private volatile String lastPartial = "";
    private volatile int skipPrerollMs;

    // ---------- call mode (the mic never closes between turns) ----------
    private volatile boolean callMode;
    /** the speaker is currently playing the answer (barge-in window / holdoff) */
    private volatile boolean speakerBusy;
    private volatile long speakerQuietMs;           // when the speaker went silent
    private volatile boolean turnOpen;              // collecting one utterance right now
    private volatile long turnOpenMs, turnSpeechMs, turnSilenceMs, voiceRunMs;
    private volatile byte[][] preroll = new byte[PREROLL_FRAMES][];
    private volatile int preIdx, preCount;
    private int callVadMs = 600, callBargeMs = 450;
    private long callLogMs;
    /** frames of speech before a turn opens when nobody is talking (avoids clicking noise) */
    private static final int CALL_MIN_SPEECH_MS = 160;
    private static final int CALL_MAX_UTTER_MS = 15000;
    /** for this long after the answer stopped playing, still treat the room as "loud" */
    private static final long SPEAKER_TAIL_HOLDOFF_MS = 2500;
    /** no barge-in during the first stretch of an answer: the echo has not been measured yet */
    private static final long BARGE_START_HOLDOFF_MS = 1000;
    private static final int PREROLL_FRAMES = 18;   // 200 ms each
    private static final int BARGE_PREROLL_FRAMES = 2;
    /** a call nobody talks in is hung up by itself */
    private static final long CALL_IDLE_HANGUP_MS = 180_000L;
    private volatile long lastCallActivityMs;
    /** when the speaker started/stopped, and how loud its own echo measures at the microphone */
    private volatile long speakerStartMs;
    /** running average of what the speaker itself measures at the microphone for this answer */
    private volatile int echoLevel;
    // silence endpointing (asr_vad_ms; 0 = off, i.e. the old "key up ends it" behaviour)
    private volatile int vadMs;
    private volatile long capStartMs, lastVoiceMs;
    private volatile boolean voicedAny, finishing;
    /** 1 Hz "what is this take hearing right now" - the only way to tell a stuck-open take
     *  (level above the bar forever, or a key that never released) from a dead mic */
    private volatile long takeLogMs;
    private volatile int takeMax;
    // the talk key is physically down: endpointing is pinned off while it stays so
    private volatile boolean pttHeld;
    private volatile int voicedMs;
    /** lower bar than the endpointing threshold: "did anybody talk at all in this utterance" */
    private volatile boolean heardAny;
    /** call mode: set when we closed a turn ourselves, so the server's answer is not "phantom" */
    private volatile boolean turnPending;
    /** what this capture session is: reading the live callMode mid-session lets a hangup
     *  push the loop into the push-to-talk endpointer and invent a 200 s "utterance" */
    private volatile boolean sessionCall;
    private int noiseFloor = 220;
    /**
     * Software AGC: the rk817 codec exposes no capture gain control, and measured
     * levels for normal speech at arm's length sit at 900-1300 while quiet speech
     * drops to ~200. Normalise every frame toward AGC_TARGET_VS (cap 8x, smoothed) so
     * *whisper* hears speech at a consistent level - the VAD deliberately stays on the
     * raw level, otherwise the gain it applies to room silence erases the margin.
     * off via config ("asr_agc").
     */
    private static final int AGC_TARGET_VS = 1300;
    private static final double AGC_MAX_GAIN = 8.0;
    private boolean agc = true;
    private double agcGain = 1.0;

    /** AudioTrack playback head (24k frames) so the AEC knows what left the speaker. */
    public interface HeadSource { long headFrames(); }

    /** Echo cancellation wiring (null disables it). */
    public void setEcho(EchoCanceler canceler, HeadSource headSource) {
        this.ec = canceler;
        this.head = headSource;
    }

    public AsrLink(Context ctx, Callback cb) {
        this.ctx = ctx;
        this.cb = cb;
    }

    /** (Re)evaluate connection based on current config. */
    public void refresh() {
        io.execute(() -> {
            String base = ConfigStore.get(ctx).asrBase();
            if (base.isEmpty()) {
                closeWs();
                connectedBase = "";
                setState("idle");
                return;
            }
            if (httpNow()) {
                closeWs();
                connectedBase = base;
                // nothing to hold open: a configured gateway is "up", each request
                // reports real trouble through setState(down) on failure
                setState("up");
                return;
            }
            if (wsOpen && base.equals(connectedBase)) return;
            if (wsOpen) {
                // the user re-pointed ASR in the web page: a live socket to the old
                // endpoint would otherwise keep being used forever
                Log.i("AsrLink", "endpoint changed " + connectedBase + " -> " + base);
                closeWs();
                backoffMs = 1000;
            }
            setState("connecting");
            connect(base);
        });
    }

    private void setState(String s) {
        if (state.equals(s)) return;
        state = s;
        Metrics.get().setAsrState(s);
        main.post(() -> cb.onState(s));
    }

    private void connect(String base) {
        connectedBase = base;
        String url = Ws.ws(base) + "/ws/asr";
        setState("connecting");
        try {
            ws = http.newWebSocket(new Request.Builder().url(url).build(), new Listener());
        } catch (Exception e) {
            Log.w("AsrLink", "connect", e);
            scheduleRetry();
        }
    }

    private void scheduleRetry() {
        if (ConfigStore.get(ctx).asrBase().isEmpty()) return;
        setState("down");
        io.schedule(this::refresh, backoffMs, TimeUnit.MILLISECONDS);
        backoffMs = Math.min(backoffMs * 2, 30000);
    }

    private void closeWs() {
        WebSocket w = ws;
        if (w != null) {
            try { w.cancel(); } catch (Exception ignored) {}
        }
        wsOpen = false;
    }

    // ---------- utterance control ----------

    public void beginUtterance() {
        if (!wsOpen && !httpNow()) return;
        if (callMode) {
            Log.i("AsrLink", "push-to-talk ignored in call mode (mic already open)");
            return;
        }
        gotPartial = false;
        gotFinal = false;
        finishing = false;
        lastPartial = "";
        vadMs = Math.max(0, ConfigStore.get(ctx).asrVadMs());
        capStartMs = lastVoiceMs = System.currentTimeMillis();
        voicedAny = false;
        heardAny = false;
        voicedMs = 0;
        pttHeld = false;
        noiseFloor = 220;
        takeLogMs = 0;
        takeMax = 0;
        utterStartMs = System.currentTimeMillis();
        try {
            sendText(new JSONObject().put("type", "reset").toString());
        } catch (Exception ignored) {}
        synchronized (hlock) { hbuf = null; }
        openCapture();
    }

    public void endUtterance() {
        if (finishing) return;
        finishing = true;
        pttHeld = false;
        stopCapture();
        if (capHttp) {
            // pure silence must not be shipped: whisper happily hallucinates sentences
            // out of quiet rooms (the WS server did its own endpointing instead)
            if (voicedAny || heardAny) httpSend("utterance");
            else {
                Log.i("AsrLink", "http asr: nothing voiced, skipping the request");
                main.post(() -> cb.onFinal(""));
            }
            return;
        }
        if (wsOpen) sendText("{\"type\":\"finish\"}");
        // Safety net: if the server sends no final within 3s, settle with the
        // last partial (or empty if we heard nothing).
        io.schedule(() -> {
            if (gotFinal) return;
            gotFinal = true;
            final String t = heardAny ? lastPartial : "";
            main.post(() -> cb.onFinal(t));
        }, 3000, TimeUnit.MILLISECONDS);
    }

    /**
     * The talk key came up. With endpointing on the mic stays open until the speaker
     * pauses (that is what "等没声音了再结束" means); only with asr_vad_ms = 0 does
     * releasing the key end the utterance, like before.
     */
    public void releasePtt() {
        if (callMode) {
            // in a call the key is only the on/off hook; releasing it must not
            // tear down the open mic (turns are closed by silence endpointing)
            Log.i("AsrLink", "releasePtt ignored in call mode");
            return;
        }
        pttHeld = false;
        long now = System.currentTimeMillis();
        lastVoiceMs = now;
        // hands-free from here on: the "the room never spoke" clock starts at the release,
        // not at the key press, so holding the key to think first is free
        if (!voicedAny) capStartMs = now;
        if (vadMs <= 0) endUtterance();
        else Log.i("AsrLink", "talk key released, mic stays open until silence (vadMs=" + vadMs + ")");
    }

    /**
     * The talk key is held: pin the mic open so a thinking pause in the middle of a
     * sentence never ships half a question (2026-12-02 site report: 话还没说完就已经发给
     * AI 了 - a 900 ms gap closed the utterance). Letting go clears it; the hard
     * MAX_UTTER_MS cap still applies while held.
     */
    public void setPttHeld(boolean held) {
        if (pttHeld == held || callMode) return;
        pttHeld = held;
        lastVoiceMs = System.currentTimeMillis();
        Log.i("AsrLink", "ptt held=" + held + (held ? " (no endpointing while held)" : " (endpointing resumes)"));
    }

    public boolean isCapturing() { return capturing; }
    public boolean isCallMode() { return callMode; }

    /** The answer is coming out of the speaker: barge-in needs a bigger margin, and the
     *  noise floor must not be dragged up by the AI's own voice. */
    public void setSpeakerBusy(boolean busy) {
        if (speakerBusy == busy) return;
        speakerBusy = busy;
        long now = System.currentTimeMillis();
        if (busy) {
            speakerStartMs = now;
            echoLevel = 0;                    // measure the echo of this answer from scratch
        } else {
            speakerQuietMs = now;
            lastCallActivityMs = now;
        }
    }

    /**
     * Enter call mode: one long conversation. The capture thread stays up and every
     * silence-bounded utterance becomes a turn, exactly like a phone call - the user
     * no longer waits for the answer before speaking, and may cut in while the answer
     * is still being read.
     */
    public void startCall() {
        if (callMode) return;
        callMode = true;                  // synchronous: the caller reports the state back
        // the auto-hangup clock must start here: a manual 挂断 leaves the previous session's
        // timestamp behind, and re-entering a call minutes later then hangs up at once
        // (measured 2026-11-08: "call idle 184217ms -> hanging up" 1 ms after "call mode on")
        lastCallActivityMs = 0;
        voiceRunMs = 0;
        turnOpen = false;
        turnPending = false;
        heardAny = false;
        preIdx = preCount = 0;
        preroll = new byte[PREROLL_FRAMES][];
        io.execute(() -> {
            if (!callMode) return;
            if (!wsOpen && !httpNow()) {
                Log.w("AsrLink", "call mode waiting for the ASR socket");
                refresh();
                return;
            }
            if (!capturing) openCapture();
            Log.i("AsrLink", "call mode on vadMs=" + callVadMs + " bargeMs=" + callBargeMs);
        });
    }

    public void stopCall() {
        if (!callMode) return;
        callMode = false;
        lastCallActivityMs = 0;
        final boolean wasOpen = turnOpen;
        turnOpen = false;
        turnPending = wasOpen;   // a final for the turn we just closed is still ours
        io.execute(() -> {
            if (capturing) {
                if (wasOpen) { if (capHttp) httpSend("turn"); else sendText("{\"type\":\"finish\"}"); }
                stopCapture();
            }
            Log.i("AsrLink", "call mode off");
        });
    }

    public void toggleCall() {
        if (callMode) stopCall(); else startCall();
    }

    /**
     * Frame-by-frame turn detection for call mode. Mirrors what the vendor voice stack
     * does: level vs an adaptive noise floor, a short speech run opens a turn (longer run
     * while the speaker is busy = deliberate barge-in), a silence run closes it.
     * Runs on the capture thread.
     */
    private void callFrame(byte[] mono, int samples, int level, long now) {
        byte[] frame = java.util.Arrays.copyOf(mono, samples * 2);
        if (lastCallActivityMs == 0) lastCallActivityMs = now;
        if (!turnOpen && !speakerBusy && now - lastCallActivityMs > CALL_IDLE_HANGUP_MS) {
            Log.i("AsrLink", "call idle " + (now - lastCallActivityMs) + "ms -> hanging up");
            lastCallActivityMs = 0;
            main.post(cb::onCallIdle);
            return;
        }
        boolean speaking = speakerBusy;
        boolean tail = now - speakerQuietMs < SPEAKER_TAIL_HOLDOFF_MS;
        if (!speaking && !tail) noiseFloor = Math.max(80, Math.min(4000, (int) (noiseFloor * 0.85 + level * 0.15)));
        // track the average, not the peak: one loud syllable must not make the rest of the
        // answer unbargable (a plain max-with-decay did exactly that, threshold -> 4000)
        if (speaking) echoLevel = (int) (echoLevel * 0.65 + level * 0.35);
        // The room noise floor is useless as a reference while the answer is playing: a quiet
        // room learns ~60, yet the speaker's own residual (after the software AEC) peaks at
        // 1700-2100, and cutting in on the very first loud frame used to interrupt the answer
        // and make the AI reply to itself. So the bar follows the echo we actually measure,
        // with an absolute floor, and the first second of playback is not bargable at all
        // (there is no echo sample yet).
        // Acoustic barge-in is opt-in (call_barge_ms > 0). Measured on this pen: the microphone
        // hears its own speaker at 1000-4300 even with the software AEC running, i.e. as loud as
        // a user - so any threshold that lets a person cut in also lets the pen cut itself off
        // and answer itself. Off (the default) the answer always plays out and 短按 203 stops it.
        boolean bargeOn = callBargeMs > 0;
        int threshold;
        if (speaking) {
            // no barge reference yet in the first second of an answer: do not guess
            threshold = (!bargeOn || now - speakerStartMs < BARGE_START_HOLDOFF_MS)
                    ? Integer.MAX_VALUE / 4
                    : Math.max(1500, echoLevel + 900);
        } else if (tail && !bargeOn) {
            threshold = Integer.MAX_VALUE / 4;
        } else if (tail) {
            // The last sentence is still ringing out of the speaker and the ASR finals for it
            // land a second or two later: without this window the pen opens a turn on its own
            // voice, and the AI cheerfully answers itself.
            threshold = Math.max(1500, echoLevel + 500);
        } else {
            threshold = Math.max(500, noiseFloor * 2 + 300);
        }
        boolean voiced = level >= threshold;
        if (now - callLogMs > 2000) {
            callLogMs = now;
            Log.i("AsrLink", "call level=" + level + " floor=" + noiseFloor + " echo=" + echoLevel
                    + " threshold=" + threshold
                    + " turn=" + turnOpen + " speaker=" + (speaking ? "busy" : (tail ? "tail" : "quiet")));
            Metrics.get().setCallLevel(level, noiseFloor, threshold);
        }

        if (!turnOpen) {
            remember(frame);
            if (voiced) lastCallActivityMs = now;
            // one unvoiced frame breaks the run: that is also what keeps the answer's own
            // voice from accumulating into a barge (its levels dip far below the margin)
            voiceRunMs = voiced ? voiceRunMs + FRAME_MS : 0;
            // callBargeMs=0 means "no acoustic barge-in", not "barge on any sound at all"
            int need = speaking ? Math.max(callBargeMs, CALL_MIN_SPEECH_MS) : CALL_MIN_SPEECH_MS;
            if (voiceRunMs < need) return;
            if (speaking && !bargeOn) return;
            int take = speaking ? BARGE_PREROLL_FRAMES : Math.min(preCount, 4);
            if (speaking) skipPrerollMs = Math.max(skipPrerollMs, 160);
            turnOpen = true;
            turnOpenMs = now;
            lastCallActivityMs = now;
            turnSpeechMs = voiceRunMs;
            turnSilenceMs = 0;
            if (capHttp) synchronized (hlock) { hbuf = null; } else sendText("{\"type\":\"reset\"}");
            for (byte[] b : prerollFrames(take)) {
                if (capHttp) { if (b != null) appendHttp(b, b.length / 2); continue; }
                WebSocket w = ws;
                if (w != null && wsOpen && b != null) w.send(ByteString.of(b));
            }
            if (speaking) {
                Log.i("AsrLink", "barge-in: level=" + level + " echoLevel=" + echoLevel
                        + " threshold=" + threshold
                        + " voiceMs=" + voiceRunMs);
                main.post(cb::onBargeIn);
            } else {
                Log.i("AsrLink", "call turn open: level=" + level + " threshold=" + threshold);
            }
            voiceRunMs = 0;
            return;
        }

        if (capHttp) appendHttp(frame, frame.length / 2);
        else {
            WebSocket w = ws;
            if (w != null && wsOpen) w.send(ByteString.of(frame));
        }
        turnSpeechMs += FRAME_MS;
        turnSilenceMs = voiced ? 0 : turnSilenceMs + FRAME_MS;
        if ((turnSpeechMs > 500 && turnSilenceMs >= callVadMs) || turnSpeechMs > CALL_MAX_UTTER_MS) {
            Log.i("AsrLink", "call turn close: speech=" + turnSpeechMs
                    + "ms silence=" + turnSilenceMs + "ms total=" + (now - turnOpenMs) + "ms");
            turnOpen = false;
            turnPending = true;   // our own finish: the final that follows belongs to this turn
            voiceRunMs = 0;
            if (capHttp) httpSend("turn"); else sendText("{\"type\":\"finish\"}");
        }
    }

    private void openCapture() {
        ConfigStore cfg = ConfigStore.get(ctx);
        int bufSize = Math.max(FRAME * 4, 8192);
        // Remeasured 2026-12-16: the mic on this board *is* on the PDM input (card 0 device
        // 1) and that is exactly what the vendor HAL feeds AudioRecord - the probe records
        // real speech at every rate (rms 700-1100, peak ~27k). The unwired one is the rk817
        // I2S capture (dev 0): a flat ~220 code floor plus a little speaker crosstalk.
        // Pointing the ALSA bridge at dev 0 is what made the pen deaf, not the hardware.
        String want = cfg.asrCapture();
        if (!want.equals("android")) {
            alsa = MicBridge.open(900);
            useAlsa = alsa != null;
        }
        boolean path = false, warmOn = false;
        if (!useAlsa) {
            // Both default off: the HAL re-asserts "Capture MIC Path" itself when the input
            // stream starts, and an unprivileged app cannot touch the mixer anyway.
            path = !cfg.micPath() || MicPath.ensure();
            warmOn = cfg.micWarm() && warm.start();
            int src = EchoTest.source(cfg.asrSource());
            rec = new AudioRecord(src, RATE,
                    AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT, bufSize * 2);
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                warm.stop();
                main.post(() -> cb.onFinal(""));
                return;
            }
            attachHwEffects(cfg.aecMode());
        }
        if (ec != null) ec.resetCapture();
        skipPrerollMs = Math.max(0, cfg.asrPrerollMs());
        callVadMs = cfg.callVadMs();
        callBargeMs = cfg.callBargeMs();
        sessionCall = callMode;
        capHttp = httpNow();
        agc = !"off".equals(ConfigStore.get(ctx).asrAgc());
        agcGain = 1.0;
        capStartMs = lastVoiceMs = System.currentTimeMillis();
        heardAny = false;
        turnOpen = false;
        turnPending = false;
        voiceRunMs = 0;
        preIdx = preCount = 0;
        preroll = new byte[PREROLL_FRAMES][];
        capturing = true;
        if (rec != null) rec.startRecording();
        main.post(() -> cb.onCapturing(true));
        Log.i("AsrLink", "capture open vadMs=" + vadMs + " cap=" + (useAlsa ? "alsa" : "android")
                + (useAlsa ? "" : " source=" + cfg.asrSource()
                        + " warm=" + warmOn + " micPathCfg=" + cfg.micPath() + " micPathOk=" + path));
        captureThread = new Thread(this::captureLoop, "asr-capture");
        captureThread.setPriority(Thread.NORM_PRIORITY + 1);
        captureThread.start();
    }

    private void stopCapture() {
        capturing = false;
        turnOpen = false;
        warm.stop();
        closeCap();
        try {
            if (rec != null) rec.stop();
            releaseHwEffects();
            rec = null;
        } catch (Exception ignored) {}
        Thread t = captureThread;
        if (t != null) {
            try { t.join(500); } catch (InterruptedException ignored) {}
            captureThread = null;
        }
        main.post(() -> cb.onAmplitude(0));
        main.post(() -> cb.onCapturing(false));
    }

    /**
     * One blocking read from whichever source is open. The fifo hands out bytes as the
     * codec produces them, so we fill the whole frame ourselves (short reads are normal).
     *
     * @return bytes read, 0 for "nothing yet", -1 for "source is gone"
     */
    private int capRead(byte[] buf) {
        if (alsa == null) return rec.read(buf, 0, buf.length);
        int off = 0;
        try {
            while (off < buf.length) {
                int n = alsa.read(buf, off, buf.length - off);
                if (n < 0) return off > 0 ? off : -1;                 // EOF: helper died
                if (n > 0) off += n;
            }
        } catch (java.io.IOException e) {
            return off > 0 ? off : -1;
        }
        return off;
    }

    private void closeCap() {
        java.io.FileInputStream f = alsa;
        alsa = null;
        useAlsa = false;
        if (f != null) {
            try { f.close(); } catch (Exception ignored) {}
        }
        MicBridge.close();
    }

    private void captureLoop() {
        byte[] buf = new byte[FRAME * 2 * 2];          // 200ms stereo
        byte[] mono = new byte[FRAME * 2];             // 200ms mono
        short[] smono = new short[FRAME];
        boolean swAec = ec != null && useSw();
        boolean byVad = false;
        while (capturing) {
            int n = capRead(buf);
            if (n < 0) {
                Log.w("AsrLink", "capture source ended mid-take");
                break;
            }
            if (n == 0) continue;
            int samples = n / 4;                        // stereo16
            long sum = 0;
            int max = 0;
            for (int i = 0; i < samples; i++) {
                int l = (buf[i*4] & 0xff) | (buf[i*4+1] << 8);
                int r = (buf[i*4+2] & 0xff) | (buf[i*4+3] << 8);
                int m = useAlsa ? l : (l + r) / 2;    // pcm0c carries the mic on the left only
                smono[i] = (short) m;
                mono[i*2] = (byte) (m & 0xff);
                mono[i*2+1] = (byte) ((m >> 8) & 0xff);
                int a = Math.abs(m);
                sum += (long) a * a;
                if (a > max) max = a;
            }
            int rms = (int) Math.sqrt((double) sum / Math.max(1, samples));

            if (skipPrerollMs > 0) {                   // HAL tail from the TTS we just stopped
                int drop = Math.min(samples, (int) (skipPrerollMs * (RATE / 1000L)));
                for (int i = 0; i < drop; i++) { mono[i*2] = 0; mono[i*2+1] = 0; smono[i] = 0; }
                skipPrerollMs -= drop * 1000 / RATE;
            }
            if (swAec) {
                long headF = head != null ? head.headFrames() : 0;
                int applied = ec.process(smono, samples, headF);
                if (applied > 0) {
                    for (int i = 0; i < samples; i++) {
                        mono[i*2] = (byte) (smono[i] & 0xff);
                        mono[i*2+1] = (byte) ((smono[i] >> 8) & 0xff);
                    }
                    Metrics.get().setAec(hwEffects != null ? "both" : "sw", ec.locked(),
                            ec.cancelDb(), ec.delayMs());
                }
            }
            // mean |sample| of what we actually stream (post preroll / AEC).
            // The endpointer runs on the *raw* level: AGC drives silence up toward
            // AGC_TARGET_VS as well, so it lifts the learned noise floor by the same factor
            // it lifts speech and nothing stays above the bar - that is how a real sentence
            // came out as "nothing voiced, skipping the request" (2026-12-16: the mic was at
            // rms ~700 while the take logged voiced=0ms).
            int vsRaw = 0;
            for (int i = 0; i < samples; i++) {
                short s = smono[i];
                vsRaw += s < 0 ? -s : s;
            }
            vsRaw = vsRaw / Math.max(1, samples);
            int vs = vsRaw;
            if (agc) {
                double target = Math.max(1.0, (double) AGC_TARGET_VS / Math.max(1, vs));
                if (target > AGC_MAX_GAIN) target = AGC_MAX_GAIN;
                agcGain = agcGain * 0.7 + target * 0.3;
                if (agcGain > 1.02) {
                    for (int i = 0; i < samples; i++) {
                        int v = (int) (smono[i] * agcGain);
                        if (v > 32767) v = 32767; else if (v < -32768) v = -32768;
                        smono[i] = (short) v;
                        mono[i*2] = (byte) (v & 0xff);
                        mono[i*2+1] = (byte) ((v >> 8) & 0xff);
                    }
                    vs = (int) Math.min(32767, vs * agcGain);
                }
            }
            final int amp = vs;
            main.post(() -> cb.onAmplitude(amp));
            if (sessionCall) {
                // call mode: nothing is uploaded until a turn opens. Streaming the whole
                // time would let the server endpoint the room noise on its own, which turns
                // an idle pen into "嗯 / 嗯 / 嗯" -> the AI answers itself -> a feedback loop.
                callFrame(mono, samples, vsRaw, System.currentTimeMillis());
                continue;
            }
            if (capHttp) appendHttp(mono, samples);
            else {
                WebSocket w = ws;
                if (w != null && wsOpen) w.send(ByteString.of(mono, 0, samples * 2));
            }
            if (vadMs > 0) {
                int level = vsRaw;
                long now = System.currentTimeMillis();
                boolean held = pttHeld;
                if (level > takeMax) takeMax = level;
                if (now - takeLogMs >= 1000) {
                    takeLogMs = now;
                    Log.i("AsrLink", "take t=" + (now - capStartMs) + "ms lvl=" + level
                            + " max=" + takeMax + " nf=" + noiseFloor
                            + " thr=" + (noiseFloor + noiseFloor + 120)
                            + " voiced=" + voicedMs + "ms held=" + held);
                }
                // held key = the speaker decides when it ends (only the 30 s ceiling bites);
                // released key = silence endpointing decides
                if (held ? now - capStartMs >= MAX_UTTER_MS : vadEnded(level, now)) {
                    byVad = true;
                    Log.i("AsrLink", "endpoint: total=" + (now - capStartMs)
                            + "ms lastVoice=" + (now - lastVoiceMs)
                            + "ms floor=" + (noiseFloor + noiseFloor + 120)
                            + " level=" + level + " voiced=" + voicedMs + "ms"
                            + (held ? " held-cap" : ""));
                    break;
                }
            }
            try {
                Thread.sleep(200 - (System.currentTimeMillis() % 200));
            } catch (InterruptedException e) {
                break;
            }
        }
        if (byVad) io.execute(this::endUtterance);
    }

    /**
     * Silence endpointing. A frame counts as speech when it is clearly above the
     * learned noise floor; once speech has been seen we finish after vadMs of
     * quiet, otherwise we give up on a silent room after EMPTY_GIVEUP_MS.
     */
    private void remember(byte[] frame) {
        preroll[preIdx] = frame;
        preIdx = (preIdx + 1) % preroll.length;
        if (preCount < preroll.length) preCount++;
    }

    /** the last n buffered frames, oldest first (the start of the sentence was already over) */
    private byte[][] prerollFrames(int n) {
        int take = Math.min(n, preCount);
        byte[][] out = new byte[take][];
        int start = (preIdx - take + preroll.length) % preroll.length;
        for (int i = 0; i < take; i++) out[i] = preroll[(start + i) % preroll.length];
        preIdx = preCount = 0;
        return out;
    }

    /**
     * Presence bar: deliberately lower than the endpointing threshold, so dropping a
     * server-side hallucination never drops a real but quiet sentence.
     */
    private int presenceFloor() {
        return Math.max(130, noiseFloor + 100);
    }

    private boolean vadEnded(int level, long now) {
        int floor = noiseFloor + noiseFloor + 120;
        if (level >= presenceFloor()) heardAny = true;
        if (level >= floor) {
            lastVoiceMs = now;
            voicedAny = true;
            voicedMs += FRAME_MS;
            return now - capStartMs >= MAX_UTTER_MS;
        }
        // never let the floor chase an empty room down: nf=4 would put the endpointing bar
        // at 2*nf+120=128, and this mic's idle hiss (~200+) then reads as speech forever,
        // so a finished sentence never endpoints (2026-12-16 "说完了，不结束转文字")
        noiseFloor = Math.max(80, Math.min(4000, (int) (noiseFloor * 0.85 + level * 0.15)));
        if (voicedAny) return now - lastVoiceMs >= pauseWindowMs();
        return now - capStartMs >= EMPTY_GIVEUP_MS;
    }

    /**
     * How long a quiet run must be before the speaker counts as done - deliberately
     * generous and growing. A one-word remark keeps the configured window, but someone who
     * has been talking for a while pauses to think, and cutting that off mid-sentence is
     * exactly what "话还没说完就发给 AI 了" was. Whisper gets the whole take either way, so
     * a late endpoint only costs latency; it never loses words.
     */
    private int pauseWindowMs() {
        if (voicedMs < 1200) return vadMs;
        if (voicedMs < 3000) return Math.max(vadMs + vadMs / 2, 1800);
        if (voicedMs < 6000) return Math.max(vadMs * 2, 2400);
        return Math.max(vadMs * 3, 2800);
    }

    private boolean useSw() {
        String m = ConfigStore.get(ctx).aecMode();
        return m.equals("sw") || m.equals("both");
    }

    // ---------- OpenAI-compatible HTTP ASR (no GPU: gateway whisper-1 etc.) ----------

    private boolean httpNow() {
        ConfigStore cfg = ConfigStore.get(ctx);
        return "http".equals(cfg.asrMode()) && !cfg.asrBase().isEmpty();
    }

    private void appendHttp(byte[] pcm, int samples) {
        synchronized (hlock) {
            if (hbuf == null) hbuf = new java.io.ByteArrayOutputStream(64 * 1024);
            hbuf.write(pcm, 0, samples * 2);
        }
    }

    private byte[] grabHttp() {
        synchronized (hlock) {
            java.io.ByteArrayOutputStream b = hbuf;
            hbuf = null;
            return b == null ? new byte[0] : b.toByteArray();
        }
    }

    /** Ship everything recorded since the last reset to {base}/audio/transcriptions. */
    private void httpSend(String tag) {
        final byte[] pcm = grabHttp();
        if (pcm.length < 3200) {                       // under 0.1 s: not worth a request
            Log.i("AsrLink", "http asr (" + tag + "): nothing to send");
            main.post(() -> cb.onFinal(""));
            return;
        }
        ConfigStore cfg = ConfigStore.get(ctx);
        String url = Ws.http(cfg.asrBase()).replaceAll("/+$", "") + "/audio/transcriptions";
        okhttp3.MultipartBody mb = new okhttp3.MultipartBody.Builder()
                .setType(okhttp3.MultipartBody.FORM)
                .addFormDataPart("file", "utterance.wav",
                        okhttp3.RequestBody.create(WAV_MT, wavWrap(pcm)))
                .addFormDataPart("model", cfg.asrModel())
                .build();
        Request.Builder rb = new Request.Builder().url(url).post(mb);
        String key = cfg.aiKey();
        if (!key.isEmpty()) rb.header("Authorization", "Bearer " + key);
        final long t0 = System.currentTimeMillis();
        httpx.newCall(rb.build()).enqueue(new okhttp3.Callback() {
            @Override public void onFailure(okhttp3.Call c, java.io.IOException e) {
                Log.w("AsrLink", "http asr (" + tag + ") failed", e);
                setState("down");
                main.post(() -> cb.onFinal(""));
            }
            @Override public void onResponse(okhttp3.Call c, okhttp3.Response r) {
                String body = "";
                try { body = r.body() != null ? r.body().string() : ""; } catch (Exception ignored) {}
                long ms = System.currentTimeMillis() - t0;
                if (r.code() == 200) {
                    String text = "";
                    try { text = new JSONObject(body).optString("text", ""); } catch (Exception ignored) {}
                    Metrics.get().setAsrLatency(ms);
                    setState("up");
                    final String t = text;
                    Log.i("AsrLink", "http asr (" + tag + ") " + ms + "ms -> "
                            + (t.length() > 40 ? t.substring(0, 40) + "…" : t));
                    main.post(() -> cb.onFinal(t));
                } else {
                    Log.w("AsrLink", "http asr (" + tag + ") HTTP " + r.code() + " "
                            + (body.length() > 160 ? body.substring(0, 160) : body));
                    setState("down");
                    main.post(() -> cb.onFinal(""));
                }
            }
        });
    }

    /** RIFF header for s16le mono at RATE (whisper-style endpoints accept wav) */
    static byte[] wavWrap(byte[] pcm) {
        int dataLen = pcm.length;
        byte[] w = new byte[44 + dataLen];
        w[0]='R'; w[1]='I'; w[2]='F'; w[3]='F';
        le32(w, 4, 36 + dataLen);
        w[8]='W'; w[9]='A'; w[10]='V'; w[11]='E';
        w[12]='f'; w[13]='m'; w[14]='t'; w[15]=' ';
        le32(w, 16, 16);
        w[20]=1;                                   // PCM
        w[22]=1;                                   // mono
        le32(w, 24, RATE);
        le32(w, 28, RATE * 2);
        w[32]=2;                                   // block align
        w[34]=16;                                  // bits
        w[36]='d'; w[37]='a'; w[38]='t'; w[39]='a';
        le32(w, 40, dataLen);
        System.arraycopy(pcm, 0, w, 44, dataLen);
        return w;
    }

    private static void le32(byte[] a, int off, int v) {
        a[off] = (byte) v; a[off+1] = (byte) (v >> 8);
        a[off+2] = (byte) (v >> 16); a[off+3] = (byte) (v >> 24);
    }

    /**
     * Platform (Java) effects. On this firmware they are unavailable - the conf has the
     * pre_processing library commented out - so this is best-effort: it reports and moves on.
     */
    private void attachHwEffects(String mode) {
        if (!(mode.equals("hw") || mode.equals("both"))) return;
        if (rec == null) return;                // the ALSA path has no audio session
        int session = rec.getAudioSessionId();
        java.util.List<Object> made = new java.util.ArrayList<>();
        try {
            android.media.audiofx.AcousticEchoCanceler a =
                    android.media.audiofx.AcousticEchoCanceler.create(session);
            if (a != null) { a.setEnabled(true); made.add(a); }
            android.media.audiofx.NoiseSuppressor n =
                    android.media.audiofx.NoiseSuppressor.create(session);
            if (n != null) { n.setEnabled(true); made.add(n); }
            android.media.audiofx.AutomaticGainControl g =
                    android.media.audiofx.AutomaticGainControl.create(session);
            if (g != null) { g.setEnabled(true); made.add(g); }
        } catch (Throwable t) {
            Log.w("AsrLink", "hw effects", t);
        }
        hwEffects = made.isEmpty() ? null : made.toArray();
        Log.i("AsrLink", "hw effects attached=" + made.size()
                + " (AEC.available=" + android.media.audiofx.AcousticEchoCanceler.isAvailable() + ")");
        Metrics.get().setAec(hwEffects != null ? "both" : "sw", false, 0, -1);
    }

    private void releaseHwEffects() {
        Object[] arr = hwEffects;
        hwEffects = null;
        if (arr == null) return;
        for (Object o : arr) {
            try {
                if (o instanceof android.media.audiofx.AcousticEchoCanceler)
                    ((android.media.audiofx.AcousticEchoCanceler) o).release();
                else if (o instanceof android.media.audiofx.NoiseSuppressor)
                    ((android.media.audiofx.NoiseSuppressor) o).release();
                else if (o instanceof android.media.audiofx.AutomaticGainControl)
                    ((android.media.audiofx.AutomaticGainControl) o).release();
            } catch (Exception ignored) {}
        }
    }

    private void sendText(String s) {
        WebSocket w = ws;
        if (w != null && wsOpen) {
            try { w.send(s); } catch (Exception ignored) {}
        }
    }

    // ---------- websocket listener ----------

    private class Listener extends WebSocketListener {
        @Override
        public void onOpen(WebSocket w, Response resp) {
            wsOpen = true;
            backoffMs = 1000;
            setState("up");
        }

        @Override
        public void onMessage(WebSocket w, String text) {
            try {
                JSONObject o = new JSONObject(text);
                String type = o.optString("type");
                if (type.equals("partial")) {
                    if (!gotPartial) {
                        gotPartial = true;
                        long lat = System.currentTimeMillis() - utterStartMs;
                        Metrics.get().setAsrLatency(lat);
                        main.post(() -> cb.onLatency(lat));
                    }
                    String s = o.optString("text");
                    lastPartial = s;
                    main.post(() -> cb.onPartial(s));
                } else if (type.equals("final")) {
                    gotFinal = true;
                    String s = o.optString("text");
                    // Our own level meter is the veto: if the mic never saw speech, anything the
                    // server "recognized" came out of room noise (measured 2026-11-08: 2.3 s of a
                    // silent room -> "嗯" -> a full AI round with MCP memory reads, pen sits on
                    // "正在思考…" for half a minute). Same rule in call mode: a final that arrives
                    // while no turn is open was endpointed by the server on its own.
                    // any of the three means our own level meter saw this utterance
                    if (!(heardAny || turnOpen || turnPending)) {
                        Log.i("AsrLink", "dropped phantom final, local VAD heard nothing: \""
                                + s + "\"");
                        if (callMode) { turnOpen = false; voiceRunMs = 0; }
                        return;
                    }
                    turnPending = false;
                    if (callMode) {
                        // call mode: the mic stays open, this turn is simply over
                        turnOpen = false;
                        voiceRunMs = 0;
                    } else if (capturing) {
                        // the server endpointed it itself: close the mic, no need to send finish
                        io.execute(() -> { finishing = true; stopCapture(); });
                    }
                    main.post(() -> cb.onFinal(s));
                } else if (type.equals("error")) {
                    if (capturing) io.execute(() -> { finishing = true; stopCapture(); });
                    main.post(() -> cb.onFinal(""));
                }
            } catch (Exception e) {
                Log.w("AsrLink", "msg", e);
            }
        }

        @Override
        public void onFailure(WebSocket w, Throwable t, Response resp) {
            wsOpen = false;
            scheduleRetry();
        }

        @Override
        public void onClosed(WebSocket w, int code, String reason) {
            wsOpen = false;
            scheduleRetry();
        }
    }

    public void destroy() {
        stopCapture();
        closeWs();
        io.shutdownNow();
    }
}
