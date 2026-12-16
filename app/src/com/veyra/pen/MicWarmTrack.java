package com.veyra.pen;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

/**
 * A silent output stream held open for exactly as long as the microphone captures.
 *
 * Why this exists (measured on the pen, 2026-12-16): the TS500's vendor audio HAL
 * (RK3326 + rk817) only feeds real samples to AudioRecord while an *output* stream
 * is also running. Record alone and the ADC route stays gated: 92% of the samples
 * are exactly zero, so the VAD sees an empty room and AsrLink skips the ASR request
 * ("nothing voiced") - no transcript, no AI call, no spoken answer. Play anything
 * through an AudioTrack at the same time and capture becomes continuous (0% zero
 * samples, noise floor -43 dBFS).
 *
 * So we play nothing on purpose: 100 ms blocks of 1-LSB dither, which is inaudible
 * but keeps AudioFlinger's output thread - and with it the codec's capture route -
 * out of standby for the whole take.
 */
public class MicWarmTrack {

    /** same output profile as TtsEngine, so both share one output thread */
    private static final int RATE = 24000;
    private static final int CHUNK = RATE / 10;         // 100 ms

    private AudioTrack track;
    private Thread pump;

    /** @return true when the silent stream is running */
    public synchronized boolean start() {
        if (track != null) return true;
        AudioTrack t = null;
        try {
            int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) {
                Log.w("VeyraMic", "warm track: minBuffer=" + min);
                return false;
            }
            AudioAttributes aa = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build();
            t = new AudioTrack(aa, fmt, Math.max(min * 2, CHUNK * 2 * 4),
                    AudioTrack.MODE_STREAM, 0);
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                Log.w("VeyraMic", "warm track: init failed, state=" + t.getState());
                t.release();
                return false;
            }
            t.setVolume(1.0f);
            t.play();
            track = t;
            pump = new Thread(this::pump, "mic-warm");
            pump.setDaemon(true);
            pump.start();
            return true;
        } catch (Exception e) {
            Log.w("VeyraMic", "warm track", e);
            if (t != null) {
                try { t.release(); } catch (Exception ignored) {}
            }
            track = null;
            return false;
        }
    }

    /** Blocking writes pace us at real time; the dither keeps the stream "not silent". */
    private void pump() {
        short[] buf = new short[CHUNK];
        int seed = 0x12345;
        try {
            while (true) {
                for (int i = 0; i < CHUNK; i++) {
                    seed = (seed * 1103515245 + 12345) & 0x7fffffff;
                    buf[i] = (short) ((seed >> 16) & 1);     // 0 or 1: -60 dBFS, inaudible
                }
                AudioTrack t = track;
                if (t == null) return;
                if (t.write(buf, 0, CHUNK) <= 0) return;     // track stopped/released
            }
        } catch (Exception ignored) {                        // released mid-write: normal stop
        }
    }

    public synchronized void stop() {
        AudioTrack t = track;
        track = null;
        Thread p = pump;
        pump = null;
        if (p != null) p.interrupt();
        if (t != null) {
            try { t.stop(); } catch (Exception ignored) {}
            try { t.release(); } catch (Exception ignored) {}
        }
    }

    public synchronized boolean isOn() {
        return track != null;
    }
}
