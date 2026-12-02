package com.veyra.pen;

import org.json.JSONObject;

/**
 * Reference-driven software AEC.
 *
 * This firmware offers nothing usable: the platform pre_processing library is
 * commented out in audio_effects.conf, and even after registering it the AOSP AEC
 * cancels 0 dB because AudioFlinger never feeds it a reference (the RK HAL does its
 * own echo cancellation through libvoiceprocess.so, which is not present). But we do
 * own the echo reference: the TTS PCM we generate ourselves, plus
 * AudioTrack.getPlaybackHeadPosition() telling us exactly which sample the DAC has
 * reached.
 *
 * So the reference index for a mic sample is anchored to the playback head instead of
 * to a fixed delay: played = head - d - (samples remaining in this block). Only `d`
 * (capture buffering + HAL + acoustic path) has to be estimated, and it is small and
 * constant, which also removes the AudioTrack buffer jitter that a fixed shift can't
 * follow.
 *
 * Cost is only paid while TTS is actually playing (barge-in), which is exactly the
 * moment the echo matters.
 */
public class EchoCanceler {

    private static final int MIC_RATE = 16000;
    private static final int TAPS = 192;             // 12 ms adaptive echo tail
    private static final int RING = MIC_RATE * 8;    // 8 s of reference
    private static final int SEARCH_LO = 5;          // ms
    private static final int SEARCH_HI = 400;        // ms
    private static final float MU = 0.6f;
    private static final float LEAK = 0.9995f;

    private final float[] ring = new float[RING];
    private long refCount;                    // absolute count of 16k ref samples written
    private long refSessionBase;              // refCount at the start of the current track
    private long micCount;                    // samples seen since capture opened
    private final float[] w = new float[TAPS];
    private final float[] xv = new float[TAPS];
    private long delay = -1;                  // physical loop delay, in 16k samples
    private float frac;                       // sub-sample refinement of delay
    private boolean locked;
    private boolean converged;
    private double echoAvg, micAvg;           // smoothed energies for double-talk
    private double confidence;
    private short[] probeMic;
    private int probeLen;
    private long probeHead;
    private double cancelDb;
    private double eraw, eout;               // cumulative energy over energetic blocks
    private int lastRmsRaw, lastRmsOut;

    public EchoCanceler() {
        reset();
    }

    public void reset() {
        java.util.Arrays.fill(w, 0f);
        delay = -1;
        frac = 0f;
        locked = false;
        converged = false;
        confidence = 0;
        echoAvg = micAvg = 0;
        cancelDb = 0;
        eraw = eout = 0;
    }

    /** New reference session (an AudioTrack was created): written index restarts at 0. */
    public void beginRefSession() {
        synchronized (ring) {
            java.util.Arrays.fill(ring, 0f);
            refCount = 0;
            refSessionBase = 0;
        }
        java.util.Arrays.fill(w, 0f);
        delay = -1;
        frac = 0f;
        locked = false;
        converged = false;
        confidence = 0;
        echoAvg = micAvg = 0;
        eraw = eout = 0;
    }

    public void resetCapture() {
        micCount = 0;
    }

    /** Feed the exact PCM handed to the AudioTrack: 24k mono s16le. */
    public void tap(byte[] pcm24le) {
        if (pcm24le == null || pcm24le.length == 0) return;
        int n = pcm24le.length / 2;
        synchronized (ring) {
            int i = 0;
            while (i + 2 < n) {
                // decimate 3:1 with a 3-tap average (cheap anti-alias; speech < 4 kHz)
                int a = sampleAt(pcm24le, i), b = sampleAt(pcm24le, i + 1), c = sampleAt(pcm24le, i + 2);
                float v = (a + b + c) / (3f * 32768f);
                ring[(int) (refCount++ % RING)] = v;
                i += 3;
            }
        }
    }

    /**
     * Cancel in place. `headFrames24` is AudioTrack.getPlaybackHeadPosition() read at
     * the same moment this mic block was read (0 when nothing is playing).
     */
    public int process(short[] mic, int len, long headFrames24) {
        if (len <= 0) return 0;
        long h16 = headFrames24 / 3;
        if (h16 <= 0 || refCount - refSessionBase < 1600) {
            locked = false;
            delay = -1;
            return 0;
        }
        if (!locked) {
            long d = search(mic, len, h16);
            if (d < 0) { micCount += len; return 0; }   // no convincing echo: stay transparent
            delay = d;
            locked = true;
            cancelDb = 0;
            eraw = eout = 0;
        }

        final float f = frac;
        int applied = 0;
        double eRaw = 0, eOut = 0;
        for (int i = 0; i < len; i++) {
            long r = h16 - delay - (len - 1 - i);
            if (r < refSessionBase || r + 1 >= refCount) continue;
            float y = 0f;
            float norm = 0f;
            for (int k = 0; k < TAPS; k++) {
                long rr = r - k;
                float x0 = (rr < refSessionBase) ? 0f : ring[(int) (rr % RING)];
                float x1 = (rr + 1 < refSessionBase) ? 0f : ring[(int) ((rr + 1) % RING)];
                float x = x0 + f * (x1 - x0);           // fractional-delay compensation
                xv[k] = x;
                y += w[k] * x;
                norm += x * x;
            }
            float s = mic[i] / 32768f;
            float e = s - y;
            // The double-talk gate only applies once the filter fits: while unconverged,
            // y is small by definition, so gating there would freeze adaptation.
            echoAvg = 0.999 * echoAvg + 0.001 * (double) y * y;
            micAvg = 0.999 * micAvg + 0.001 * (double) s * s;
            float mu = (converged && micAvg > 2.2 * echoAvg) ? MU * 0.05f : MU;
            if (norm > 1e-6f) {
                float g = mu * e / (norm + 0.005f);
                for (int k = 0; k < TAPS; k++) w[k] = LEAK * w[k] + g * xv[k];
            }
            mic[i] = (short) Math.max(-32768f, Math.min(32767f, e * 32768f));
            eRaw += (double) s * s;
            eOut += (double) e * e;
            applied++;
        }
        micCount += len;

        if (applied > 0) {
            double raw = eRaw / applied, out = eOut / applied;
            lastRmsRaw = (int) Math.round(Math.sqrt(raw) * 32768);
            lastRmsOut = (int) Math.round(Math.sqrt(out) * 32768);
            double db = raw > 1e-12 && out > 1e-12 ? 10 * Math.log10(raw / out) : 0;
            if (db < 0) db = 0;
            if (lastRmsRaw > 400) {                    // silent reference blocks say nothing
                eraw += raw;
                eout += out;
                double agg = eout > 1e-12 ? 10 * Math.log10(eraw / eout) : 0;
                cancelDb = agg < 0 ? 0 : agg;
                if (cancelDb > 5.0) converged = true;
            }
        }
        return applied;
    }

    /** Correlation search over the physical loop delay; returns samples, or -1 if no peak. */
    private long search(short[] mic, int len, long h16) {
        long lo = SEARCH_LO * (MIC_RATE / 1000), hi = SEARCH_HI * (MIC_RATE / 1000);
        hi = Math.min(hi, h16 - refSessionBase - 1);
        if (hi <= lo) return -1;
        probeMic = mic;
        probeLen = len;
        probeHead = h16;

        long best = -1;
        double bestScore = 0, winSum = 0;
        int winN = 0;
        for (long step = 16; step >= 1; step = step == 1 ? 0 : (step == 16 ? 4 : 1)) {
            long localBest = -1;
            double localScore = 0;
            for (long d = lo; d <= hi; d += step) {
                double c = corr(d);
                if (step == 16) { winSum += c; winN++; }
                if (c > localScore) { localScore = c; localBest = d; }
            }
            if (localBest < 0) continue;
            best = localBest;
            bestScore = localScore;
            lo = Math.max(SEARCH_LO * (MIC_RATE / 1000), best - 4 * step);
            hi = Math.min(h16 - refSessionBase - 1, best + 4 * step);
            if (step == 1) break;
        }
        double winMean = winN > 0 ? winSum / winN : 0;
        confidence = bestScore;
        // a tonal or ambiguous signal scores high at every lag; demand a distinct peak
        if (best < 0 || bestScore < 0.3 || bestScore < winMean + 0.08) return -1;
        frac = subSample(best, bestScore);
        return best;
    }

    private double corr(long d) {
        double num = 0, nr = 0, nm = 0;
        for (int i = 0; i < probeLen; i += 3) {
            long r = probeHead - d - (probeLen - 1 - i);
            if (r < refSessionBase || r >= refCount) continue;
            float x = ring[(int) (r % RING)];
            float m = probeMic[i] / 32768f;
            num += x * m; nr += (double) x * x; nm += (double) m * m;
        }
        if (nr < 1e-9 || nm < 1e-9) return 0;
        return num / Math.sqrt(nr * nm);
    }

    /** Parabolic interpolation around the integer peak -> sub-sample delay estimate. */
    private float subSample(long peak, double peakScore) {
        double a = corr(peak - 1), c = corr(peak + 1);
        double denom = a - 2 * peakScore + c;
        if (denom >= -1e-9) return 0f;
        float f = (float) (0.5 * (a - c) / denom);
        if (f > 0.5f) f = 0.5f;
        if (f < -0.5f) f = -0.5f;
        return f;
    }

    private static int sampleAt(byte[] b, int i) {
        int v = (b[i * 2] & 0xff) | (b[i * 2 + 1] << 8);
        return v > 32767 ? v - 65536 : v;
    }

    public boolean locked() { return locked; }
    public double cancelDb() { return cancelDb; }
    public int delayMs() { return delay < 0 ? -1 : (int) (delay / (MIC_RATE / 1000)); }
    public double confidence() { return confidence; }
    public int lastRmsRaw() { return lastRmsRaw; }
    public int lastRmsOut() { return lastRmsOut; }

    public JSONObject status() {
        JSONObject o = new JSONObject();
        try {
            o.put("locked", locked)
             .put("delay_ms", delayMs())
             .put("sub_ms", (double) Math.round(frac * 0.0625 * 1000) / 1000)
             .put("taps", TAPS)
             .put("confidence", (double) Math.round(confidence * 1000) / 1000)
             .put("converged", converged)
             .put("cancel_db", (double) Math.round(cancelDb * 10) / 10)
             .put("rms_raw", lastRmsRaw)
             .put("rms_out", lastRmsOut);
        } catch (Exception ignored) {}
        return o;
    }
}
