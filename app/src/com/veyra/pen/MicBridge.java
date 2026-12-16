package com.veyra.pen;

import java.io.File;
import java.io.FileInputStream;

/**
 * Reads the microphone straight from ALSA, past the vendor audio HAL.
 *
 * The TS500's HAL (audio.primary.rk30board.so) opens the *PDM* back end (card 0 /
 * device 1) for every Android capture request - whatever source, rate or channel
 * mask the app asks for. That PDM input is not wired to anything on this board, so
 * AudioRecord hands us digital silence: 79-92% of the samples are exactly zero.
 * The analog microphone hangs off the rk817 codec on card 0 / device 0, and a
 * direct ALSA capture there is clean and continuous (0% zeros, -43 dBFS noise floor).
 *
 * So a root helper (tools/micd.sh, started by init) runs
 *     tinycap fifo -D 0 -d 0 -c 2 -r 16000 -b 16
 * and we read that fifo. The helper only captures while the marker file exists, so
 * the mic is not hot when the pen is idle.
 *
 * Layout (world accessible, nothing secret in it):
 *   /data/local/tmp/veyra/mic/mic.on   written by us: "capture please"
 *   /data/local/tmp/veyra/mic/pcm.fifo 16 kHz stereo s16le, left channel = mic
 */
final class MicBridge {

    static final String DIR = "/data/local/tmp/veyra/mic";
    static final String ON = DIR + "/mic.on";
    static final String FIFO = DIR + "/pcm.fifo";

    private MicBridge() {}

    /** @param waitMs how long to wait for the helper to attach to the fifo */
    static FileInputStream open(final int waitMs) {
        try {
            File f = new File(FIFO);
            if (!f.exists()) return null;                 // helper not installed
            if (!new File(DIR).isDirectory()) return null;
            new File(ON).createNewFile();
        } catch (Exception e) {
            return null;
        }
        final FileInputStream[] got = new FileInputStream[1];
        Thread t = new Thread(() -> {
            try { got[0] = new FileInputStream(FIFO); } catch (Exception ignored) {}
        }, "mic-bridge");
        t.setDaemon(true);
        t.start();
        try {
            t.join(waitMs);
        } catch (InterruptedException ignored) {}
        if (got[0] == null) {
            close();
            return null;
        }
        return got[0];
    }

    /** Drop the request so the helper stops capturing. */
    static void close() {
        try { new File(ON).delete(); } catch (Exception ignored) {}
    }
}
