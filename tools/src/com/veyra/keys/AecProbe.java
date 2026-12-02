package com.veyra.keys;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.util.Random;

/**
 * Echo-path probe: plays a deterministic excitation through the speaker while
 * capturing from the mic, and dumps both signals so the host can measure how much
 * of the playback leaks into the capture (and whether the platform cancelled any
 * of it). Run twice with different sources to A/B platform AEC support:
 *
 *   app_process64 -Djava.class.path=/data/local/tmp/veyra/veyra-keys.jar \
 *     /system/bin com.veyra.keys.AecProbe <outPrefix> [seconds=3] [src=mic|vc|comm|unproc] [play=1]
 *
 * Writes <outPrefix>.ref.raw (24k mono s16le, exactly what was played) and
 * <outPrefix>.mic.raw (16k stereo s16le, exactly what the mic heard).
 */
public final class AecProbe {

    private static final int REF_RATE = 24000;
    private static final int MIC_RATE = 16000;

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("usage: AecProbe <outPrefix> [seconds] [src] [play]");
            return;
        }
        String prefix = args[0];
        int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 3;
        int source = source(args.length > 2 ? args[2] : "mic");
        boolean play = args.length <= 3 || !"0".equals(args[3]);

        System.out.println("framework effects: AEC.available=" + AcousticEchoCanceler.isAvailable()
                + " NS.available=" + NoiseSuppressor.isAvailable()
                + " AGC.available=" + AutomaticGainControl.isAvailable());
        System.out.println("source=" + source + " seconds=" + seconds + " play=" + play);

        // deterministic band-limited excitation (300-3000 Hz chirp, good for correlation)
        byte[] ref = new byte[REF_RATE * seconds * 2];
        double ph = 0;
        Random rnd = new Random(1234);
        for (int i = 0; i < REF_RATE * seconds; i++) {
            double f = 300 + 2700 * (i / (double) (REF_RATE * seconds));
            ph += 2 * Math.PI * f / REF_RATE;
            int v = (int) (9000 * Math.sin(ph));
            // short silence gaps so the correlation peak is unambiguous
            if ((i / (REF_RATE / 10)) % 4 == 3) v = 0;
            ref[i * 2] = (byte) (v & 0xff);
            ref[i * 2 + 1] = (byte) ((v >> 8) & 0xff);
        }
        write(prefix + ".ref.raw", ref);

        int minIn = AudioRecord.getMinBufferSize(MIC_RATE, AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minIn, 4096) * 4;
        // the legacy ctor SIGBUSes inside android_media_AudioRecord_setup when run from
        // app_process64 on this build; the Builder form works
        AudioRecord rec = new AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(MIC_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                .setBufferSizeInBytes(bufSize)
                .build();
        System.out.println("AudioRecord state=" + rec.getState());
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
            System.out.println("AudioRecord init failed for source=" + source);
            return;
        }
        System.out.println("audioSession=" + rec.getAudioSessionId()
                + " aecOnSession=" + safeEffect(rec.getAudioSessionId()));

        ByteArrayOutputStream mic = new ByteArrayOutputStream();
        rec.startRecording();

        AudioTrack tr = null;
        if (play) {
            AudioAttributes aa = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setSampleRate(REF_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build();
            int min = AudioTrack.getMinBufferSize(REF_RATE, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            tr = new AudioTrack(aa, fmt, Math.max(min * 2, 32768), AudioTrack.MODE_STREAM, 0);
            tr.play();
        }

        // playback must be sequential for the saved .ref.raw to be the exact timeline
        Thread player = null;
        if (tr != null) {
            final AudioTrack ftr = tr;
            player = new Thread(() -> {
                int chunk = REF_RATE / 10 * 2;   // 100 ms
                for (int off = 0; off < ref.length; off += chunk) {
                    int n = Math.min(chunk, ref.length - off);
                    if (ftr.write(ref, off, n) <= 0) break;
                }
            }, "aec-play");
            player.start();
        }

        byte[] buf = new byte[bufSize];
        long t0 = System.currentTimeMillis();
        while (System.currentTimeMillis() - t0 < seconds * 1000L) {
            int n = rec.read(buf, 0, buf.length);
            if (n > 0) mic.write(buf, 0, n);
        }
        if (player != null) player.join(5000);
        long head = tr != null ? tr.getPlaybackHeadPosition() : -1;
        rec.stop();
        rec.release();
        if (tr != null) { tr.stop(); tr.release(); }

        byte[] m = mic.toByteArray();
        write(prefix + ".mic.raw", m);
        System.out.println("mic bytes=" + m.length + " ref bytes=" + ref.length
                + " headFrames=" + head);
        // quick on-device levels (L/R) so a run is readable without pulling files
        int n = m.length / 4;
        long sL = 0, sR = 0;
        int maxL = 0, maxR = 0;
        for (int i = 0; i < n; i++) {
            int l = (short) ((m[i * 4] & 0xff) | (m[i * 4 + 1] << 8));
            int r = (short) ((m[i * 4 + 2] & 0xff) | (m[i * 4 + 3] << 8));
            sL += (long) l * l; sR += (long) r * r;
            if (Math.abs(l) > maxL) maxL = Math.abs(l);
            if (Math.abs(r) > maxR) maxR = Math.abs(r);
        }
        System.out.println("mic rms L=" + (long) Math.sqrt((double) sL / Math.max(1, n))
                + " R=" + (long) Math.sqrt((double) sR / Math.max(1, n))
                + " max L=" + maxL + " R=" + maxR);
    }

    private static String safeEffect(int session) {
        try {
            AcousticEchoCanceler a = AcousticEchoCanceler.create(session);
            NoiseSuppressor ns = NoiseSuppressor.create(session);
            AutomaticGainControl agc = AutomaticGainControl.create(session);
            String s = "create()=" + (a != null) + "/" + (ns != null) + "/" + (agc != null);
            if (a != null) a.release();
            if (ns != null) ns.release();
            if (agc != null) agc.release();
            return s;
        } catch (Throwable t) {
            return "effect create threw " + t;
        }
    }

    private static int source(String s) {
        if (s.equals("vc") || s.equals("voice_comm")) return MediaRecorder.AudioSource.VOICE_COMMUNICATION;
        if (s.equals("comm")) return MediaRecorder.AudioSource.VOICE_COMMUNICATION;
        if (s.equals("unproc")) return MediaRecorder.AudioSource.UNPROCESSED;
        if (s.equals("cam")) return MediaRecorder.AudioSource.CAMCORDER;
        if (s.equals("mic")) return MediaRecorder.AudioSource.MIC;
        return Integer.parseInt(s);
    }

    private static void write(String path, byte[] data) throws Exception {
        FileOutputStream f = new FileOutputStream(path);
        f.write(data);
        f.close();
    }
}
