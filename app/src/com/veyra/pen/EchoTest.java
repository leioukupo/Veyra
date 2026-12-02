package com.veyra.pen;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.util.Log;

import org.json.JSONObject;

/**
 * Self-contained echo benchmark: plays a deterministic excitation out of the pen's
 * own speaker while recording from its own mic, then reports how much of that
 * playback leaked into the capture and how much the canceller removed.
 *
 * Doubles as the platform-AEC report (Java effects availability + which capture
 * source was used), which is what the web page's "回声自检" button needs.
 */
public class EchoTest {

    private static final int MIC_RATE = 16000;
    private static final int REF_RATE = 24000;

    public static JSONObject run(Context ctx, int seconds, int source, EchoCanceler ec, boolean hwEffects, boolean dump) {
        JSONObject r = new JSONObject();
        AudioRecord rec = null;
        AudioTrack tr = null;
        try {
            r.put("source", sourceName(source));
            r.put("hw_aec_available", AcousticEchoCanceler.isAvailable());
            r.put("hw_ns_available", NoiseSuppressor.isAvailable());
            r.put("hw_agc_available", AutomaticGainControl.isAvailable());

            int min = AudioTrack.getMinBufferSize(REF_RATE, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (min < 0) return r.put("ok", false).put("detail", "AudioTrack minBuffer=" + min);

            byte[] ref = excitation(seconds);

            int chMask = AudioFormat.CHANNEL_IN_STEREO;
            int bufIn = Math.max(MIC_RATE * 2 * 2, 8192) * 2;
            rec = new AudioRecord(source, MIC_RATE, chMask, AudioFormat.ENCODING_PCM_16BIT, bufIn);
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                return r.put("ok", false).put("detail", "AudioRecord init 失败（source=" + sourceName(source) + "）");
            }
            int session = rec.getAudioSessionId();
            boolean aecOn = false, nsOn = false, agcOn = false;
            AcousticEchoCanceler aec = null; NoiseSuppressor ns = null; AutomaticGainControl agc = null;
            if (hwEffects) {
                try {
                    aec = AcousticEchoCanceler.create(session);
                    if (aec != null) { aec.setEnabled(true); aecOn = aec.getEnabled(); }
                    ns = NoiseSuppressor.create(session);
                    if (ns != null) { ns.setEnabled(true); nsOn = ns.getEnabled(); }
                    agc = AutomaticGainControl.create(session);
                    if (agc != null) { agc.setEnabled(true); agcOn = agc.getEnabled(); }
                } catch (Throwable e) {
                    Log.w("EchoTest", "effect create", e);
                }
            }
            r.put("hw_aec_attached", aecOn).put("hw_ns_attached", nsOn).put("hw_agc_attached", agcOn);

            AudioAttributes aa = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setSampleRate(REF_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build();
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            int vol = am != null ? am.getStreamVolume(AudioManager.STREAM_MUSIC) : -1;
            int maxVol = am != null ? am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : -1;
            r.put("music_volume", vol + "/" + maxVol);

            if (ec != null) ec.beginRefSession();
            tr = new AudioTrack(aa, fmt, Math.max(min * 2, 32768), AudioTrack.MODE_STREAM, 0);
            if (tr.getState() != AudioTrack.STATE_INITIALIZED) {
                return r.put("ok", false).put("detail", "AudioTrack init 失败");
            }

            final AudioTrack ftr = tr;
            final EchoCanceler fec = ec;
            Thread player = new Thread(() -> {
                int chunk = REF_RATE / 20 * 2;                 // 50 ms
                for (int off = 0; off < ref.length; off += chunk) {
                    int n = Math.min(chunk, ref.length - off);
                    if (ftr.write(ref, off, n) <= 0) break;
                    if (fec != null) {
                        byte[] piece = new byte[n];
                        System.arraycopy(ref, off, piece, 0, n);
                        fec.tap(piece);
                    }
                }
            }, "echo-play");

            short[] raw = new short[MIC_RATE];                 // captured (mixed L+R)
            long[] sums = new long[2];                        // [0]=raw, [1]=cancelled
            long[] counts = new long[2];
            int maxRaw = 0, maxOut = 0;

            rec.startRecording();
            tr.play();
            player.start();

            java.io.File dir = ctx.getExternalFilesDir(null);
            java.io.DataOutputStream fRef = null, fMic = null, fOut = null;
            java.io.Writer fMeta = null;
            if (dump && dir != null) {
                try {
                    fRef = new java.io.DataOutputStream(new java.io.FileOutputStream(new java.io.File(dir, "e_ref.raw")));
                    fMic = new java.io.DataOutputStream(new java.io.FileOutputStream(new java.io.File(dir, "e_mic.raw")));
                    fOut = new java.io.DataOutputStream(new java.io.FileOutputStream(new java.io.File(dir, "e_out.raw")));
                    fMeta = new java.io.FileWriter(new java.io.File(dir, "e_meta.jsonl"));
                    fRef.write(ref);
                } catch (Exception e) { Log.w("EchoTest", "dump", e); }
            }

            byte[] buf = new byte[2048 * 4];
            long t0 = System.currentTimeMillis();
            short[] mono = new short[1024];
            while (System.currentTimeMillis() - t0 < seconds * 1000L) {
                int n = rec.read(buf, 0, buf.length);
                if (n <= 0) continue;
                int samples = n / 4;
                if (samples > mono.length) samples = mono.length;
                for (int i = 0; i < samples; i++) {
                    int l = (short) ((buf[i * 4] & 0xff) | (buf[i * 4 + 1] << 8));
                    int rr = (short) ((buf[i * 4 + 2] & 0xff) | (buf[i * 4 + 3] << 8));
                    mono[i] = (short) ((l + rr) / 2);
                }
                System.arraycopy(mono, 0, raw, 0, samples);
                long head = ftr.getPlaybackHeadPosition();
                int applied = 0;
                if (ec != null) applied = ec.process(mono, samples, head);
                if (fMic != null) {
                    try {
                        for (int i = 0; i < samples; i++) { fMic.writeShort(raw[i]); fOut.writeShort(mono[i]); }
                        JSONObject m = new JSONObject();
                        m.put("t", System.currentTimeMillis() - t0).put("head", head).put("len", samples)
                         .put("applied", applied).put("ec", ec != null ? ec.status() : new JSONObject());
                        fMeta.write(m.toString()); fMeta.write("\n"); fMeta.flush();
                    } catch (Exception e) { Log.w("EchoTest", "dump write", e); }
                }
                for (int i = 0; i < samples; i++) {
                    long a = raw[i];
                    sums[0] += a * a;
                    if (Math.abs(raw[i]) > maxRaw) maxRaw = Math.abs(raw[i]);
                    if (i < applied) {
                        long b = mono[i];
                        sums[1] += b * b;
                        if (Math.abs(mono[i]) > maxOut) maxOut = Math.abs(mono[i]);
                    }
                }
                counts[0] += samples;
                counts[1] += applied;
            }
            player.join(3000);
            rec.stop();
            tr.stop();
            if (fRef != null) {
                try { fRef.close(); fMic.close(); fOut.close(); fMeta.close(); } catch (Exception ignored) {}
                r.put("dump_dir", dir.getAbsolutePath());
            }

            double rawRms = counts[0] > 0 ? Math.sqrt((double) sums[0] / counts[0]) : 0;
            double outRms = counts[1] > 0 ? Math.sqrt((double) sums[1] / counts[1]) : 0;
            double db = (rawRms > 1 && outRms > 0.0001) ? 20 * Math.log10(rawRms / outRms) : 0;
            if (db < 0) db = 0;

            r.put("ok", true)
             .put("seconds", seconds)
             .put("rms_raw", (long) rawRms)
             .put("rms_cancelled", counts[1] > 0 ? (long) outRms : -1)
             .put("cancel_db", (double) Math.round(db * 10) / 10)
             .put("max_raw", maxRaw).put("max_cancelled", maxOut)
             .put("cancelled_samples", counts[1])
             .put("aec", ec != null ? ec.status() : new JSONObject());
            if (ec == null) r.put("detail", "未启用软件 AEC（只看 rms_raw）");
            else if (counts[1] == 0) r.put("detail", "没抓到回声（播放太轻，或播放与录音没重叠）");
        } catch (Exception e) {
            Log.w("EchoTest", "run", e);
            try { r.put("ok", false).put("detail", "异常: " + e.getMessage()); } catch (Exception ignored) {}
        } finally {
            if (rec != null) { try { rec.release(); } catch (Exception ignored) {} }
            if (tr != null) { try { tr.release(); } catch (Exception ignored) {} }
        }
        return r;
    }

    /**
     * Randomised noise bursts: a periodic or tonal excitation correlates strongly at
     * almost every lag, which makes the delay search ambiguous. Random burst/gap
     * lengths plus white content give one sharp, unambiguous correlation peak.
     */
    private static byte[] excitation(int seconds) {
        int n = REF_RATE * seconds;
        double[] d = new double[n];
        java.util.Random rnd = new java.util.Random(20261103L);
        int i = 0;
        while (i < n) {
            int burst = REF_RATE * (20 + rnd.nextInt(45)) / 1000;
            for (int k = 0; k < burst && i < n; k++, i++) d[i] = rnd.nextDouble() * 2 - 1;
            i += REF_RATE * (45 + rnd.nextInt(85)) / 1000;
        }
        byte[] out = new byte[n * 2];
        for (i = 0; i < n; i++) {
            double a = i > 0 ? d[i - 1] : 0, b = d[i], c = i + 1 < n ? d[i + 1] : 0;
            int v = (int) (11000 * (a + 2 * b + c) / 4);
            out[i * 2] = (byte) (v & 0xff);
            out[i * 2 + 1] = (byte) ((v >> 8) & 0xff);
        }
        return out;
    }

    static int source(String s) {
        if (s == null) return MediaRecorder.AudioSource.MIC;
        if (s.equals("voice_comm") || s.equals("vc") || s.equals("comm"))
            return MediaRecorder.AudioSource.VOICE_COMMUNICATION;
        if (s.equals("unproc")) return 9;                      // AudioSource.UNPROCESSED (API 29+)
        if (s.equals("cam")) return MediaRecorder.AudioSource.CAMCORDER;
        if (s.equals("voice_rec")) return MediaRecorder.AudioSource.VOICE_RECOGNITION;
        return MediaRecorder.AudioSource.MIC;
    }

    static String sourceName(int s) {
        switch (s) {
            case MediaRecorder.AudioSource.MIC: return "mic";
            case MediaRecorder.AudioSource.VOICE_COMMUNICATION: return "voice_comm";
            case MediaRecorder.AudioSource.VOICE_RECOGNITION: return "voice_rec";
            case MediaRecorder.AudioSource.CAMCORDER: return "camcorder";
            default: return "src" + s;
        }
    }
}
