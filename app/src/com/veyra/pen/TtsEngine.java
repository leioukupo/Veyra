package com.veyra.pen;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * TTS engine. Splits text into sentences, streams them over one
 * {ttsBase}/ws/tts connection and plays 24k mono s16le PCM through an AudioTrack.
 *
 * Two input modes:
 *  - speak(text)          : a complete text (replay / final answer).
 *  - beginStream/appendStream/endStream : incremental (AI streaming answer):
 *    completed sentences are carved out and queued as they arrive, so audio
 *    starts before the answer is complete.
 *
 * Two things this design is picky about, both learned the hard way:
 *
 *  1) The TTS server answers {text} with start -> PCM -> end and then *keeps the
 *     socket open*. Nothing is ever closed by the server, so the queue must be
 *     pumped on "end" (and the same socket accepts the next sentence, which also
 *     hides the reconnect + first-synthesis latency: PREFETCH sentences are kept
 *     in flight, so the track never starves between sentences).
 *  2) An AudioTrack that sits open without data gets dropped from AudioFlinger's
 *     active list ("BUFFER TIMEOUT") and the HAL closes the output stream; the
 *     client keeps writing into it and hears nothing at all. So a track is
 *     created on the first PCM byte and released as soon as it has drained.
 */
public class TtsEngine {

    public interface Callback {
        void onState(String state);      // idle | speaking
        void onAmplitude(int rms);
        void onFirstChunk(long ms);      // first synthesis of a stream (latency)
    }

    private static final int OUT_RATE = 24000;
    /** Sentences kept in flight (the server synthesizes them serially). */
    private static final int PREFETCH = 2;
    /** HTTP syntheses in flight: each request costs ~2.5 s TTFB, overlap them hard. */
    private static final int HTTP_PREFETCH = 6;
    /** HTTP mode packs sentences up to this many chars: fewer round trips, no gap
     *  between what should be one continuous breath. 100 keeps every pack well ahead
     *  of playback when several synthesize in parallel; one huge pack would serialise
     *  the gateway again and the player would starve mid-stream. */
    private static final int HTTP_PACK_CHARS = 100;
    /** the first packet may be a little longer than one sentence: its audio has to outlast
     *  the synthesis of the next one, otherwise the player stalls at the first boundary */
    private static final int FIRST_PACK_CHARS = 48;
    /** Queue empty for this long and nothing left to play -> drop the track. */
    private static final int IDLE_DROP_MS = 2500;
    /** A socket that says nothing for this long while a chunk is owed is dead. */
    private static final int CHUNK_IDLE_MS = 15000;

    private final Context ctx;
    private final Callback cb;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService io =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "tts");
                t.setDaemon(true);
                return t;
            });

    private final OkHttpClient http = new OkHttpClient.Builder().dns(VeyraDns.get())
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build();
    // OpenAI-compatible synthesis: {base}/audio/speech, response_format=pcm (24k mono s16le)
    private final OkHttpClient httpx = new OkHttpClient.Builder().dns(VeyraDns.get())
            .connectTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build();
    private static final okhttp3.MediaType JSON_MT = okhttp3.MediaType.parse("application/json");
    /** synthesis in flight, in play order (HTTP mode; guarded by lock) */
    private final Deque<HttpChunk> hq = new ArrayDeque<>();
    private volatile boolean playerOn;
    /**
     * Bumped by every resetQueues(): a player loop that belongs to an older take must
     * stop touching the track, otherwise an interrupt leaves it writing stale audio.
     */
    private volatile long ttsGen;
    /** packets dispatched this stream (guarded by lock): #1 stays short, later ones pack */
    private int dispatched;
    /** last synthesis/connection outcome, for the status dot (HTTP mode has no socket) */
    private volatile boolean lastBad;
    private static final class HttpChunk {
        final String text;
        final long t0 = System.currentTimeMillis();
        /** PCM as it arrives: the player consumes these pieces once each, so reading a
         *  20 s answer no longer copies the whole buffer on every 60 ms tick. */
        final java.util.ArrayDeque<byte[]> parts = new java.util.ArrayDeque<>();
        volatile boolean gotPcm;      // first PCM already measured
        volatile boolean done;        // full body read
        volatile boolean failed;      // request died / body not audio
        HttpChunk(String text) { this.text = text; }
    }

    private final Object lock = new Object();
    private final Deque<String> queue = new ArrayDeque<>();    // waiting to send
    private final Deque<String> sent = new ArrayDeque<>();     // sent, awaiting "end"
    private final Deque<Long> sentAt = new ArrayDeque<>();     // when each was sent
    private final StringBuilder streamBuf = new StringBuilder();

    private WebSocket sock;              // guarded by lock
    private volatile boolean watchdogOn; // exactly one watchdog chain
    private volatile EchoCanceler echoCanceler;
    private volatile AudioTrack track;
    private volatile boolean trackOn;
    private volatile boolean streamOpen;   // beginStream()..endStream() window
    private volatile boolean finished;     // no more text will be queued
    private volatile String lastText = "";
    /**
     * The track is created stopped and only started once some PCM is queued.
     * play() on an empty 192 KB buffer makes AudioFlinger's mixer pull, find
     * nothing, and drop the track from its active list ~600 ms later
     * (logcat: "BUFFER TIMEOUT: remove(4096) from active list"); a short sentence
     * then never reaches the DAC at all -- getPlaybackHeadPosition() stays 0 and
     * 播报/回答 sounds dead, while a long one (still streaming when the timer
     * fires) plays fine. Observed on the pen 2026-12-03.
     */
    private static final int PREBUFFER_FRAMES = 7200;   // 0.3 s at 24 kHz
    private boolean started = false;
    private int bufFrames = 0;
    /**
     * A MODE_STREAM track is only kept in AudioFlinger's active list while the client
     * keeps publishing: with a 192 KB buffer a short sentence is published in one go,
     * nothing follows, and ~600 ms later the mixer drops it
     * ("BUFFER TIMEOUT: remove(4096) from active list") -- head position stays 0 and
     * the sentence is simply not heard (measured 2026-12-03: <=2.6 s answers silent,
     * >=7 s answers fine). So the device buffer stays modest and the cushion is made
     * in software: while one utterance is still waiting for the next synthesized take,
     * the keeper feeds the track real-time silence, which both prevents the underrun
     * that made sentences stutter and keeps the track scheduled.
     */
    private static final int KEEP_FRAMES = 1440;        // 60 ms of silence at 24 kHz
    /** how much audio should always be sitting in the track while we wait for a take */
    private static final int PAD_TARGET_FRAMES = 7200;  // 0.3 s at 24 kHz
    private final Object wlock = new Object();
    private final byte[] silence = new byte[KEEP_FRAMES * 2];
    private volatile long lastWriteAt = 0;
    private volatile boolean jobOpen = false;
    private volatile boolean draining = false;
    private volatile String state = "idle";

    // per-stream bookkeeping (drain detection + the summary log)
    private volatile long framesWritten;   // frames fed to the *current* track
    private long lastHead;
    private long lastAdvanceAt;
    private long lastAct;
    private int chunkSeq;
    private long streamBytes;
    private long firstChunkMs = -1;

    /** Feed the AEC the exact PCM we play (and let it read the playback head). */
    public void setEchoCanceler(EchoCanceler ec) { this.echoCanceler = ec; }

    /** Frames already handed to the DAC, 24k (0 = nothing playing). */
    public long headFrames() {
        AudioTrack t = track;
        return (t != null && trackOn) ? t.getPlaybackHeadPosition() : 0;
    }

    public TtsEngine(Context ctx, Callback cb) {
        this.ctx = ctx;
        this.cb = cb;
    }

    /** re-publish availability after config changes (called by CoreService) */
    public void refresh() { publishAvail(); }

    // ---------- public ----------

    /** Speak a complete answer. */
    public void speak(String text) {
        if (text == null || text.trim().isEmpty()) return;
        resetQueues();
        lastText = text;
        // say() before speakable(): speakable throws '~' away and that is what marks "-3~1℃"
        // as a range; enqueue() normalizes again (idempotent) for the streaming path
        for (String c : split(Md.speakable(Speech.say(text)))) enqueue(c);
        finished = true;
        if (queue.isEmpty()) { setState("idle"); return; }
        setState("speaking");
        io.execute(this::pump);
    }

    /** Replay last text (202 key: hold = playing). */
    public void replay() {
        if (!lastText.isEmpty()) speak(lastText);
    }

    /** Stop everything now. */
    public void stop() {
        resetQueues();
        closeSocket("stop");
        releaseTrack();
        setState("idle");
    }

    public boolean isSpeaking() {
        return state.equals("speaking");
    }

    // ---------- incremental (AI streaming) ----------

    public void beginStream() {
        resetQueues();
        lastText = "";
        streamOpen = true;
        setState("speaking");
    }

    /** Feed an answer delta; completed sentences are carved out and queued. */
    public void appendStream(String delta) {
        if (!streamOpen || delta == null || delta.isEmpty()) return;
        streamBuf.append(delta);
        lastText = streamBuf.toString();
        boolean added = false;
        for (String s : takeSentences(streamBuf)) {
            if (enqueue(s)) added = true;
        }
        if (added) io.execute(this::pump);
    }

    /** End the stream; flush the remaining tail. */
    public void endStream() {
        if (!streamOpen) return;
        streamOpen = false;
        String rest = streamBuf.toString().trim();
        streamBuf.setLength(0);
        if (!rest.isEmpty()) for (String s : split(rest)) enqueue(s);
        finished = true;
        io.execute(this::pump);
    }

    // ---------- internals ----------

    private void resetQueues() {
        ttsGen++;
        synchronized (lock) {
            queue.clear();
            sent.clear();
            sentAt.clear();
            for (HttpChunk x : hq) x.failed = true;
            hq.clear();
            dispatched = 0;
        }
        streamOpen = false;
        finished = false;
        streamBuf.setLength(0);
        chunkSeq = 0;
        streamBytes = 0;
        firstChunkMs = -1;
        lastHead = 0;
    }

    /** Clean one sentence and queue it; false when nothing is left to say. */
    private boolean enqueue(String raw) {
        // Speech.say runs BEFORE Md.speakable(): speakable drops markdown noise including '~',
        // and that is exactly the character that tells us "-3~1℃" is a range (2026-12-17)
        String clean = Md.speakable(Speech.say(raw));
        if (clean.isEmpty()) return false;
        synchronized (lock) {
            queue.add(clean);
        }
        return true;
    }

    private static final char[] SPLIT = {'。', '！', '？', '；', '.', '!', '?', '\n', '、'};

    /**
     * Sentence end at i - a dot between two digits is a decimal point, not a full stop.
     * Without this "气温3.5度" was cut into "气温3" + "5度" and read as "三" then "五点"
     * (2026-12-17), which is also why every decimal sounded wrong.
     */
    static boolean boundary(CharSequence s, int i) {
        char c = s.charAt(i);
        boolean hit = false;
        for (char p : SPLIT) if (c == p) { hit = true; break; }
        if (!hit) return false;
        if (c == '.' && i == s.length() - 1) return false;   // "…3." at the end: wait for more
        if (c == '.' && i > 0 && i + 1 < s.length()
                && Character.isDigit(s.charAt(i - 1)) && Character.isDigit(s.charAt(i + 1)))
            return false;
        return true;
    }

    /** Split a complete text into <=60-char sentence chunks. */
    static List<String> split(String text) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            cur.append(c);
            if (boundary(text, i) || cur.length() >= 60) {
                String t = cur.toString().trim();
                if (!t.isEmpty()) out.add(t);
                cur.setLength(0);
            }
        }
        String t = cur.toString().trim();
        if (!t.isEmpty()) out.add(t);
        return out;
    }

    /** Carve out completed sentences from a growing buffer (in place). */
    static List<String> takeSentences(StringBuilder buf) {
        List<String> out = new ArrayList<>();
        while (true) {
            int end = -1;
            for (int i = 8; i < buf.length(); i++) {
                if (boundary(buf, i)) { end = i; break; }
            }
            if (end < 0 && buf.length() >= 60) end = 59;
            if (end < 0) break;
            String s = buf.substring(0, end + 1).trim();
            if (!s.isEmpty()) out.add(s);
            buf.delete(0, end + 1);
        }
        return out;
    }

    /** Send whatever fits the prefetch window (opening the socket when needed). */
    private void pump() {
        boolean drained = false;
        boolean sendDead = false;
        boolean startPlayer = false;
        List<HttpChunk> toSend = null;
        String base = ConfigStore.get(ctx).ttsBase();
        boolean httpMode = "http".equals(ConfigStore.get(ctx).ttsMode());
        synchronized (lock) {
            if (base.isEmpty()) {
                queue.clear();
                sent.clear();
                for (HttpChunk x : hq) x.failed = true;
                hq.clear();
                drained = true;
            } else if (httpMode) {
                // start up to PREFETCH synths; their PCM streams into per-chunk buffers
                // and the player consumes them in order (writePcm paces the pipeline)
                while (hq.size() < HTTP_PREFETCH && !queue.isEmpty()) {
                    String text = queue.poll();
                    dispatched++;
                    // pack into <=100-char breaths: fewer round trips, and parallel synths
                    // stay ahead of playback. The first packet is deliberately smaller (the
                    // voice should start after one small synthesis) but not one bare sentence:
                    // a 15-char take is ~4 s of audio while the next synthesis takes 5-6 s,
                    // and the player then waits at the first boundary.
                    int cap = dispatched == 1 ? FIRST_PACK_CHARS : HTTP_PACK_CHARS;
                    StringBuilder sb = new StringBuilder(text);
                    while (!queue.isEmpty()) {
                        String nxt = queue.peek();
                        if (sb.length() + nxt.length() > cap) break;
                        queue.poll();
                        // a markdown bullet line ends with no punctuation at all, so packing
                        // two of them together ran them into one breath ("…有会明早 10:30…",
                        // 2026-12-17). Give the voice a pause wherever the text has none.
                        if (sb.length() > 0 && "。！？；，、：.!?".indexOf(sb.charAt(sb.length() - 1)) < 0)
                            sb.append('，');
                        sb.append(nxt);
                    }
                    text = sb.toString();
                    HttpChunk hc = new HttpChunk(text);
                    hq.add(hc);
                    if (toSend == null) toSend = new ArrayList<>();
                    toSend.add(hc);
                }
                drained = queue.isEmpty() && hq.isEmpty();
                startPlayer = !playerOn && !hq.isEmpty();
            } else {
                if (sock == null && !queue.isEmpty()) openSocket(Ws.ws(base) + "/ws/tts");
                while (sock != null && !queue.isEmpty() && sent.size() < PREFETCH) {
                    String chunk = queue.poll();
                    sent.add(chunk);
                    sentAt.add(System.currentTimeMillis());
                    if (!sock.send(request(chunk))) { sendDead = true; break; }
                }
                drained = queue.isEmpty() && sent.isEmpty();
                if (drained && sock != null) { closeSocketLocked("stream over"); }
            }
        }
        if (sendDead) {
            failSocket("send on a closed socket");
            return;
        }
        if (toSend != null) {
            String url = Ws.http(base).replaceAll("/+$", "") + "/audio/speech";
            for (HttpChunk hc : toSend) synthHttp(hc, url);
        }
        if (startPlayer) {
            // the player loop blocks in writePcm for the whole utterance, so it must not
            // run on io: while it did, a later pump() queued behind it and the next take's
            // synthesis was only issued 11 s after the text was ready (keeper meanwhile
            // fed 11 s of silence into an open track) - observed 2026-12-03
            playerOn = true;
            Thread t = new Thread(this::httpPlayer, "tts-player");
            t.setDaemon(true);
            t.start();
        }
        armWatchdog();
        if (drained) {
            if (finished) finishWhenDrained();
            else scheduleIdleDrop();          // AI still thinking: do not starve a track
        }
    }

    private String request(String chunk) {
        JSONObject o = new JSONObject();
        try {
            o.put("text", chunk);
            o.put("voice", ConfigStore.get(ctx).ttsVoice());
            o.put("speed", ConfigStore.get(ctx).ttsSpeed());
        } catch (Exception ignored) {}
        return o.toString();
    }

    private void openSocket(String url) {     // caller holds lock
        lastAct = System.currentTimeMillis();
        sock = http.newWebSocket(new Request.Builder().url(url).build(), new WebSocketListener() {
            @Override
            public void onMessage(WebSocket socket, String text) {
                if (socket != sock) return;
                lastAct = System.currentTimeMillis();
                try {
                    JSONObject o = new JSONObject(text);
                    String type = o.optString("type");
                    if (type.equals("start")) {
                        int rate = o.optInt("sample_rate", OUT_RATE);
                        if (rate != OUT_RATE) {
                            Log.w("TtsEngine", "server rate " + rate + " != " + OUT_RATE + ", will misplay");
                        }
                    } else if (type.equals("end")) {
                        String chunk;
                        long t0;
                        synchronized (lock) {
                            chunk = sent.isEmpty() ? "" : sent.poll();
                            t0 = sentAt.isEmpty() ? lastAct : sentAt.poll();
                        }
                        Log.i("TtsEngine", "chunk#" + (++chunkSeq) + " done: " + abbrev(chunk)
                                + " -> " + (System.currentTimeMillis() - t0) + " ms");
                        io.execute(TtsEngine.this::pump);
                    } else if (type.equals("error")) {
                        Log.w("TtsEngine", "tts error: " + o.optString("message"));
                        failSocket("tts error");
                    }
                } catch (Exception e) {
                    Log.w("TtsEngine", "msg", e);
                }
            }

            @Override
            public void onMessage(WebSocket socket, ByteString bytes) {
                if (socket != sock) return;
                lastAct = System.currentTimeMillis();
                byte[] b = bytes.toByteArray();
                streamBytes += b.length;
                if (firstChunkMs < 0) {
                    Long t0;
                    synchronized (lock) { t0 = sentAt.peek(); }
                    firstChunkMs = System.currentTimeMillis() - (t0 == null ? lastAct : t0);
                    Metrics.get().setTtsLatency(firstChunkMs);
                    final long lat = firstChunkMs;
                    main.post(() -> cb.onFirstChunk(lat));
                }
                writePcm(b);
                if (echoCanceler != null) echoCanceler.tap(b);
                int max = 0;
                for (int i = 0; i + 1 < b.length; i += 2) {
                    int v = (short) ((b[i] & 0xff) | (b[i + 1] << 8));
                    int a = Math.abs(v);
                    if (a > max) max = a;
                }
                final int amp = max;
                main.post(() -> cb.onAmplitude(amp));
            }

            @Override
            public void onClosed(WebSocket socket, int code, String reason) {
                if (socket != sock) return;
                synchronized (lock) { if (sock == socket) sock = null; }
                io.execute(TtsEngine.this::pump);
            }

            @Override
            public void onFailure(WebSocket socket, Throwable t, Response resp) {
                if (socket != sock) return;
                Log.w("TtsEngine", "ws", t);
                failSocket(t == null ? "ws failure" : String.valueOf(t.getMessage()));
            }
        });
    }

    /** Drop the socket and re-queue anything that was owed an answer. */
    private void failSocket(String why) {
        int retry;
        synchronized (lock) {
            if (sock != null) { sock.cancel(); sock = null; }
            retry = requeueLocked();
        }
        Log.w("TtsEngine", "socket failed (" + why + "), " + retry + " chunk(s) re-queued");
        lastBad = true;
        publishAvail();
        io.execute(this::pump);
    }

    private int requeueLocked() {            // caller holds lock
        int n = 0;
        while (!sent.isEmpty()) { queue.addFirst(sent.pollLast()); n++; }
        sent.clear();
        sentAt.clear();
        return n;
    }

    private void closeSocket(String why) {
        synchronized (lock) { closeSocketLocked(why); }
    }

    private void closeSocketLocked(String why) {   // caller holds lock
        if (sock == null) return;
        sock.close(1000, why);
        sock = null;
    }

    /** Nothing came back for a while: the connection is dead, do not hang the answer. */
    private void armWatchdog() {
        if (watchdogOn) return;
        watchdogOn = true;
        io.schedule(() -> {
            watchdogOn = false;                 // this chain is over; re-arm if still needed
            WebSocket s;
            synchronized (lock) { s = sock; }
            if (s == null) return;
            long idle = System.currentTimeMillis() - lastAct;
            boolean owed;
            synchronized (lock) { owed = !sent.isEmpty(); }
            if (idle > CHUNK_IDLE_MS) {
                if (owed) failSocket("silent " + idle + " ms");
                else closeSocket("idle " + idle + " ms");
            } else {
                armWatchdog();
            }
        }, CHUNK_IDLE_MS / 3, TimeUnit.MILLISECONDS);
    }

    /** Create a track only when there is PCM to feed it. Synchronized because the keeper
     *  (io thread) and the player loop (its own thread) can both arrive here at once. */
    private synchronized void ensureTrack() {
        if (trackOn) return;
        int minBuf = AudioTrack.getMinBufferSize(OUT_RATE,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioAttributes aa = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
        AudioFormat fmt = new AudioFormat.Builder()
                .setSampleRate(OUT_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();
        // sessionId 0 => let AudioFlinger allocate a fresh audio session
        // (-1 is invalid and throws IllegalArgumentException on 8.1)
        if (echoCanceler != null) echoCanceler.beginRefSession();
        // 1 s of device buffer. It used to be 192 KB (~4 s) to survive a slow
        // synthesis round trip, but that is exactly what made short answers play
        // nothing at all; the gap is bridged by the keeper instead.
        int bufBytes = Math.max(minBuf * 4, OUT_RATE * 2);
        bufFrames = bufBytes / 2;
        track = new AudioTrack(aa, fmt, bufBytes, AudioTrack.MODE_STREAM, 0);
        track.setVolume(1.0f);
        framesWritten = 0;
        lastHead = 0;
        lastAdvanceAt = System.currentTimeMillis();
        started = false;              // play() comes after the first PCM is queued
        jobOpen = true;
        draining = false;
        lastWriteAt = System.currentTimeMillis();
        trackOn = true;
        io.schedule(this::keepAlive, 60, TimeUnit.MILLISECONDS);
        Log.i("TtsEngine", "track ready (" + bufBytes + " B, "
                + (bufBytes / (OUT_RATE * 2)) + " s buffer)");
    }

    private void releaseTrack() {
        AudioTrack t = track;
        track = null;
        trackOn = false;
        started = false;
        jobOpen = false;
        framesWritten = 0;
        if (t != null) {
            try { t.stop(); } catch (Exception ignored) {}
            try { t.release(); } catch (Exception ignored) {}
        }
        main.post(() -> cb.onAmplitude(0));
    }

    /**
     * Keep the track published (and underrun-free) while the next take is coming. Only
     * while the player loop is NOT running: the player pads the track itself when it has
     * nothing to write, and a second writer interleaving 60 ms of silence between the
     * player's pieces is exactly the mid-sentence stutter this used to cause.
     */
    private void keepAlive() {
        if (!trackOn || !jobOpen || draining) return;
        if (!playerOn) {
            long since = System.currentTimeMillis() - lastWriteAt;
            if (since > 40) {
                padTrack();
                Log.d("TtsEngine", "keeper fed silence (" + since + " ms since the last real write)");
            }
        }
        io.schedule(this::keepAlive, 60, TimeUnit.MILLISECONDS);
    }

    /**
     * Top the track up with silence while the next take is still being synthesized. Padding
     * one 60 ms piece per 60 ms sleep drifts behind the DAC and underruns (measured on the
     * pen 2026-12-03: BUFFER TIMEOUT ~0.6 s after the track started), so pad against what
     * is really still queued in the track.
     */
    private void padTrack() {
        for (int i = 0; i < 24; i++) {
            if (!trackOn || !jobOpen || draining) return;
            AudioTrack t = track;
            long head = (t != null && started) ? t.getPlaybackHeadPosition() : 0;
            if (framesWritten - head >= PAD_TARGET_FRAMES) return;
            writePcm(silence);
        }
    }

    /** Blocking write: the AudioTrack buffer paces the network feed for us. */
    private void writePcm(byte[] b) {
        try {
            if (!trackOn) ensureTrack();
            AudioTrack t = track;
            if (t == null || !trackOn) return;
            int off = 0;
            synchronized (wlock) {
            while (off < b.length) {
                // while stopped the buffer is the only thing that can accept data,
                // so never ask for more than fits: a blocking write with nobody
                // consuming would hang the feed thread
                int want = b.length - off;
                if (!started) {
                    if (framesWritten >= PREBUFFER_FRAMES) { startTrack(); continue; }
                    int room = bufFrames - (int) framesWritten - 2400;
                    if (room <= 0) { startTrack(); continue; }
                    want = Math.min(want, room * 2);
                }
                int n = t.write(b, off, want);
                if (n <= 0) break;
                off += n;
                framesWritten += n / 2;
                lastWriteAt = System.currentTimeMillis();
            }
            }
        } catch (Exception e) {
            Log.w("TtsEngine", "write", e);
        }
    }

    /** Start the (already prebuffered) track exactly once. */
    private void startTrack() {
        if (started) return;
        AudioTrack t = track;
        if (t == null) return;
        started = true;
        try { t.play(); } catch (Exception ignored) {}
        Log.i("TtsEngine", "track started with " + framesWritten + " frames prebuffered");
    }

    // ---------- OpenAI-compatible synthesis (no GPU: gateway tts-1 etc.) ----------

    /** One POST /audio/speech; the PCM body streams into the chunk as the gateway synthesizes. */
    private void synthHttp(HttpChunk hc, String url) {
        try {
            ConfigStore cfg = ConfigStore.get(ctx);
            JSONObject o = new JSONObject();
            o.put("model", cfg.ttsModel());
            o.put("input", hc.text);
            String voice = cfg.ttsVoice();
            if (voice.isEmpty() || ConfigStore.DEF_TTS_VOICE.equals(voice)) voice = "alloy";
            o.put("voice", voice);
            o.put("speed", cfg.ttsSpeed());
            o.put("response_format", "pcm");
            Request.Builder rb = new Request.Builder().url(url)
                    .post(okhttp3.RequestBody.create(JSON_MT, o.toString()));
            String key = cfg.aiKey();
            if (!key.isEmpty()) rb.header("Authorization", "Bearer " + key);
            httpx.newCall(rb.build()).enqueue(new okhttp3.Callback() {
                @Override public void onFailure(okhttp3.Call c, java.io.IOException e) {
                    Log.w("TtsEngine", "http synth failed: " + abbrev(hc.text), e);
                    failChunk(hc);
                }
                @Override public void onResponse(okhttp3.Call c, okhttp3.Response r) {
                    try {
                        if (!r.isSuccessful()) {
                            String b = r.body() != null ? r.body().string() : "";
                            Log.w("TtsEngine", "http synth HTTP " + r.code() + " "
                                    + (b.length() > 160 ? b.substring(0, 160) : b));
                            failChunk(hc);
                            return;
                        }
                        okio.BufferedSource src = r.body().source();
                        byte[] tmp = new byte[8192];
                        boolean first = !hc.gotPcm;
                        int n;
                        while ((n = src.read(tmp)) > 0) {
                            synchronized (hc.parts) {
                                hc.parts.add(java.util.Arrays.copyOf(tmp, n));
                            }
                            synchronized (lock) { streamBytes += n; }
                            if (first) {
                                first = false;
                                hc.gotPcm = true;
                                lastBad = false;
                                publishAvail();
                                long lat = System.currentTimeMillis() - hc.t0;
                                if (firstChunkMs < 0) firstChunkMs = lat;
                                Metrics.get().setTtsLatency(lat);
                                final long f = lat;
                                main.post(() -> cb.onFirstChunk(f));
                                Log.i("TtsEngine", "http chunk#" + (++chunkSeq) + " first PCM in "
                                        + lat + " ms: " + abbrev(hc.text));
                            }
                        }
                        hc.done = true;
                    } catch (Exception e) {
                        Log.w("TtsEngine", "http body", e);
                        failChunk(hc);
                    } finally {
                        try { r.close(); } catch (Exception ignored) {}
                    }
                }
            });
        } catch (Exception e) {
            failChunk(hc);
        }
    }

    /**
     * Plays hq strictly in order while later synths stream ahead. This is where the
     * PREFETCH=2 pays off: chunk 2 is already downloading while chunk 1 is audible,
     * so sentence gaps stay near zero even though the gateway synthesizes serially.
     */
    private void httpPlayer() {
        final long gen = ttsGen;
        try {
            while (true) {
                if (gen != ttsGen) break;
                HttpChunk hc;
                synchronized (lock) { hc = hq.peek(); if (hc == null) break; }
                int waited = 0;
                while (true) {
                    if (gen != ttsGen) { hc.failed = true; break; }
                    byte[] fresh;
                    synchronized (hc.parts) { fresh = hc.parts.poll(); }
                    if (fresh != null) {
                        writePcm(fresh);
                        if (echoCanceler != null) echoCanceler.tap(fresh);
                        int max = 0;
                        for (int i = 0; i + 1 < fresh.length; i += 2) {
                            int v = (short) ((fresh[i] & 0xff) | (fresh[i + 1] << 8));
                            int a = Math.abs(v);
                            if (a > max) max = a;
                        }
                        final int amp = max;
                        main.post(() -> cb.onAmplitude(amp));
                        continue;
                    }
                    // nothing buffered: the take is over when the body is read (or died)
                    if (hc.failed || hc.done) break;
                    padTrack();             // keep the track live while the gateway synthesizes
                    waited += 60;
                    if (System.currentTimeMillis() - hc.t0 > CHUNK_IDLE_MS * 4) {
                        Log.w("TtsEngine", "http synth silent: " + abbrev(hc.text));
                        failChunk(hc);
                        break;
                    }
                    Thread.sleep(60);
                }
                if (waited > 300) Log.i("TtsEngine", "http gap after chunk#" + chunkSeq
                        + ": waited " + waited + " ms for the next take (keeper bridges it)");
                synchronized (lock) { if (!hq.isEmpty() && hq.peek() == hc) hq.poll(); }
                // a slot just freed: pull the next pack in now, otherwise queued text waits
                // for the whole stream to drain and the player runs dry (observed 2026-12-02:
                // chunk 3 was only created 18 s late, so playback hit an underrun gap)
                io.execute(this::pump);
            }
        } catch (InterruptedException ignored) {
        } finally {
            playerOn = false;
        }
        io.execute(this::pump);     // text may have arrived while we were exiting
    }

    private void setState(String s) {
        if (state.equals(s)) return;
        state = s;
        publishAvail();
        main.post(() -> cb.onState(s));
    }

    /**
     * The dot answers "can the pen speak?", not "is it speaking now": configured and
     * not last-known-broken = green; only an empty tts_base (or a dead endpoint) is not.
     */
    private void publishAvail() {
        boolean configured = !ConfigStore.get(ctx).ttsBase().isEmpty();
        String st;
        if ("speaking".equals(state)) st = "up";
        else if (!configured) st = "idle";
        else st = lastBad ? "down" : "up";
        Metrics.get().setTtsState(st);
    }

    /** one failed synth is enough to call the endpoint down until something works */
    private void failChunk(HttpChunk hc) {
        hc.failed = true;
        lastBad = true;
        publishAvail();
    }

    /** AI is thinking / calling tools: don't leave a starving track behind. */
    private void scheduleIdleDrop() {
        io.schedule(() -> {
            boolean waiting;
            synchronized (lock) { waiting = !finished && queue.isEmpty() && sent.isEmpty(); }
            if (!waiting) return;
            AudioTrack t = track;
            if (t == null || !trackOn) return;
            if (t.getPlaybackHeadPosition() < framesWritten) return;   // still draining
            Log.i("TtsEngine", "gap: dropping idle track (" + framesWritten + " frames played)");
            releaseTrack();
        }, IDLE_DROP_MS, TimeUnit.MILLISECONDS);
    }

    /** Everything sent: let the tail play out, then release. */
    private void finishWhenDrained() {
        startTrack();                 // a text shorter than the prebuffer still has to play
        jobOpen = false;              // no more keeper silence: let the tail drain out
        if (draining) return;         // one drain pass per utterance
        draining = true;
        io.execute(() -> checkDrained(0));
    }

    private void checkDrained(int tries) {
        if (track == null && state.equals("idle")) return;   // already reported
        AudioTrack t = track;
        long head = (t != null && trackOn) ? t.getPlaybackHeadPosition() : 0;
        boolean advanced = head != lastHead;
        lastHead = head;
        long now = System.currentTimeMillis();
        if (advanced) lastAdvanceAt = now;
        long pending = framesWritten - head;
        boolean playing = t != null && trackOn && pending > 0;
        // getPlaybackHeadPosition can report the same value across one 250 ms poll while the
        // buffer still holds a second or two of audio, and releasing there cuts the end of the
        // sentence off (observed 2026-12-02: 1.6 s of the tail swallowed). Give the DAC the
        // time its own queue says it needs, with a bounded stall budget.
        long needMs = pending * 1000L / OUT_RATE + 1200;
        if (playing && (advanced || tries < 8 || now - lastAdvanceAt < needMs)) {
            io.schedule(() -> checkDrained(tries + 1), 250, TimeUnit.MILLISECONDS);
            return;
        }
        boolean stalled = playing;           // PCM still queued but the DAC stopped
        long frames = framesWritten;
        releaseTrack();
        setState("idle");
        // how much of the timeline is actual speech and how much is padding silence: that
        // is the number behind "the answer has pauses in it"
        long speech = streamBytes / 2;
        Log.i("TtsEngine", "stream done: " + chunkSeq + " chunk(s), fed " + frames
                + " frames, played " + head + " (" + (head / OUT_RATE) + " s: "
                + (speech / OUT_RATE) + " s speech + " + ((head - speech) / OUT_RATE)
                + " s padding), first " + firstChunkMs + " ms"
                + (stalled ? "  <-- STALLED: the track stopped consuming" : ""));
    }

    private static String abbrev(String s) {
        if (s == null) return "";
        s = s.replace('\n', ' ');
        return s.length() > 40 ? s.substring(0, 40) + "…" : s;
    }

    public void destroy() {
        stop();
        io.shutdownNow();
    }
}
