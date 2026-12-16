package com.veyra.pen;

import android.util.Log;

/**
 * Re-asserts the rk817 ADC route with {@code tinymix} before a take.
 *
 * Control 1 is "Capture MIC Path" (OFF / Main Mic / Hands Free Mic / BT Sco Mic).
 * The vendor HAL writes it back to MIC OFF every time the input stream goes to
 * standby, and the stock boot scripts leave it OFF - with it OFF the ADC returns
 * digital silence, no matter what AudioRecord asks for. Setting it once at boot is
 * not enough, so the app sets it at the start of every capture (tools/micpath.sh
 * does the same as root at boot for everything outside the app).
 *
 * The pen runs a userdebug build with permissive SELinux, so the app may write the
 * mixer itself; if that ever stops working we log it once and stay quiet.
 */
public final class MicPath {

    /** null = never tried, FALSE = not usable from this process, TRUE = works */
    private static volatile Boolean supported;

    private MicPath() {}

    /** @return true when the route was confirmed as Main Mic */
    public static boolean ensure() {
        Boolean known = supported;
        if (known != null && !known) return false;
        try {
            Process p = new ProcessBuilder("/system/bin/sh", "-c",
                    "/system/bin/tinymix 1 1; /system/bin/tinymix")
                    .redirectErrorStream(true).start();
            byte[] out = readAll(p);
            int rc = p.waitFor();
            boolean mainMic = rc == 0 && new String(out).contains("Capture MIC Path")
                    && new String(out).contains("Main Mic");
            if (!mainMic) {
                supported = false;
                Log.w("VeyraMic", "tinymix path failed rc=" + rc + " out="
                        + new String(out).replace('\n', ' '));
            } else {
                supported = true;
            }
            return mainMic;
        } catch (Exception e) {
            supported = false;
            Log.w("VeyraMic", "tinymix path", e);
            return false;
        }
    }

    private static byte[] readAll(Process p) throws java.io.IOException {
        java.io.InputStream in = p.getInputStream();
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        byte[] tmp = new byte[512];
        int n;
        while ((n = in.read(tmp)) > 0) b.write(tmp, 0, n);
        return b.toByteArray();
    }
}
