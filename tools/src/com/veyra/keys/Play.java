package com.veyra.keys;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;

/**
 * Play a raw PCM file through the Android audio stack (AudioTrack), i.e. exactly the
 * path com.veyra.pen uses — unlike tinyplay, which bypasses the HAL and cannot open
 * the PCM device while the framework owns it.
 *
 * Diagnostics value: proves the speaker works and that the HAL applies the output
 * route (Playback Path -> SPK), and it lets the pen's own mic feed a real utterance
 * into ASR without a human speaking.
 *
 * Run as root: app_process64 -Djava.class.path=/data/local/tmp/veyra/veyra-keys.jar \
 *   /system/bin com.veyra.keys.Play <raw-pcm-file> [rate] [channels]
 * (mono s16le, e.g. the /ws/tts stream from the TTS server saved without a WAV header)
 */
public final class Play {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("usage: Play <raw-pcm-file> [rate] [channels]");
            return;
        }
        int rate = args.length > 1 ? Integer.parseInt(args[1]) : 24000;
        int ch = args.length > 2 ? Integer.parseInt(args[2]) : 1;

        byte[] pcm;
        try (FileInputStream in = new FileInputStream(args[0])) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            pcm = bo.toByteArray();
        }
        double seconds = pcm.length / (double) (rate * ch * 2);
        System.out.println("play " + args[0] + ": " + pcm.length + " bytes, "
                + rate + " Hz, " + ch + " ch, " + Math.round(seconds * 100) / 100.0 + " s");

        int chMask = ch == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        int min = AudioTrack.getMinBufferSize(rate, chMask, AudioFormat.ENCODING_PCM_16BIT);
        // Same construction as com.veyra.pen TtsEngine.ensureTrack(): on this board the
        // legacy (streamType, ...) constructor opens the HAL output stream but the mixer
        // never consumes the buffer (getPlaybackHeadPosition() stays 0 => no sound).
        AudioAttributes aa = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
        AudioFormat fmt = new AudioFormat.Builder()
                .setSampleRate(rate)
                .setChannelMask(chMask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();
        AudioTrack tr = new AudioTrack(aa, fmt, Math.max(min * 2, 32768),
                AudioTrack.MODE_STREAM, 0);
        if (tr.getState() != AudioTrack.STATE_INITIALIZED) {
            System.out.println("AudioTrack init failed");
            return;
        }
        long t0 = System.currentTimeMillis();
        tr.play();
        int off = 0;
        while (off < pcm.length) {
            int len = Math.min(Math.max(min, 2048), pcm.length - off);
            if (tr.write(pcm, off, len) < 0) {
                System.out.println("write failed at " + off);
                break;
            }
            off += len;
            // stay roughly real-time so a mic can pick it up while it plays
            if (off < pcm.length) Thread.sleep(40);
        }

        // Wait out the tail, but never hang: the HAL can stall (head position stops
        // advancing) when the output stream is wedged, and an unbounded loop then
        // leaves the process alive holding the PCM device.
        long wantMs = Math.round(seconds * 1000.0);
        long deadline = t0 + wantMs + 4000;
        long lastMs = -1;
        long stallSince = t0;
        while (System.currentTimeMillis() < deadline) {
            long headMs = tr.getPlaybackHeadPosition() * 1000L / rate;
            if (headMs >= wantMs) break;
            if (headMs != lastMs) {
                lastMs = headMs;
                stallSince = System.currentTimeMillis();
            } else if (System.currentTimeMillis() - stallSince > 2000) {
                System.out.println("playback stalled at " + headMs + " ms of " + wantMs + " ms");
                break;
            }
            Thread.sleep(20);
        }
        tr.stop();
        tr.release();
        System.out.println("done in " + (System.currentTimeMillis() - t0) + " ms, head=" + lastMs + " ms");
    }
}
