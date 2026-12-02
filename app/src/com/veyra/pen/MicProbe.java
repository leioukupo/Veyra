package com.veyra.pen;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;

/** One-shot mic probe: 3s capture, returns stats + writes PCM to app external dir. */
public class MicProbe {

    public static JSONObject probe(Context ctx, int rate, int ch, int ms) {
        JSONObject r = new JSONObject();
        try {
            int cm = ch == 1 ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO;
            int bufSize = rate * ch * 2 * 2;
            AudioRecord rec = new AudioRecord(MediaRecorder.AudioSource.MIC, rate, cm,
                    AudioFormat.ENCODING_PCM_16BIT, bufSize * 2);
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                return r.put("ok", false).put("detail", "AudioRecord init failed");
            }
            File outDir = ctx.getExternalFilesDir(null);
            if (outDir == null) outDir = ctx.getFilesDir();
            File out = new File(outDir, "veyra_mic.pcm");
            long total = 0, sumsq = 0, maxv = 0, nonsilent = 0;
            FileOutputStream f = new FileOutputStream(out);
            rec.startRecording();
            long t0 = System.currentTimeMillis();
            byte[] buf = new byte[bufSize];
            while (System.currentTimeMillis() - t0 < ms) {
                int n = rec.read(buf, 0, buf.length);
                if (n <= 0) continue;
                f.write(buf, 0, n);
                total += n;
                for (int i = 0; i < n - 1; i += 2) {
                    short v = (short) ((buf[i] & 0xff) | (buf[i + 1] << 8));
                    sumsq += (long) v * v;
                    if (Math.abs(v) > maxv) maxv = Math.abs(v);
                    if (Math.abs(v) > 500) nonsilent++;
                }
            }
            rec.stop();
            f.close();
            int s = (int) (total / 2);
            long rms = s > 0 ? (long) Math.sqrt((double) sumsq / s) : 0;
            r.put("ok", s > 0)
             .put("rate", rate).put("ch", ch)
             .put("samples", s)
             .put("max", maxv).put("rms", rms)
             .put("nonsilent_pct", s > 0 ? 100 * nonsilent / s : 0)
             .put("out", out.getAbsolutePath());
        } catch (Exception e) {
            Log.e("MicProbe", "probe", e);
            try { r.put("ok", false).put("detail", e.toString()); } catch (Exception ignored) {}
        }
        return r;
    }
}
