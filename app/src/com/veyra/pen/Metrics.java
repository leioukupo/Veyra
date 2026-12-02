package com.veyra.pen;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.util.Log;

import java.io.BufferedReader;
import java.io.FileReader;
import java.lang.ProcessBuilder;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** Device metrics + latency samples. Callers may invoke at ~2s cadence. */
public final class Metrics {

    public static final class Sample {
        public int[] cpuPct = new int[4];      // per core
        public int cpuTotal;
        public int gpuMhz;
        public long memTotalKb, memAvailKb, swapTotalKb, swapFreeKb;
        public long[] dataBytes = new long[3]; // /data /system /oem
        public long[] dataFree  = new long[3];
        public int[] tempMilli = new int[3];   // soc / gpu / battery
        public String[] tempType = new String[3];
        public int battPct; public String battPlugged;
        public long netRxKb, netTxKb;
        // latency samples (ms), -1 = no sample yet
        public double asrFirstPartialMs = -1, ttsFirstChunkMs = -1, aiFirstTokenMs = -1;
        // service states: "idle" "up" "down"
        public String asrState = "idle", ttsState = "idle", aiState = "idle", gwState = "idle";
        public String mcpState = "idle"; public int mcpTools;
        public String gwAgent = ""; public int gwAgents, gwOnline;
        public String gwReason = "";
        public int cxSessions;
        public String aecMode = "off"; public boolean aecLocked;
        public double aecCancelDb; public int aecShiftMs = -1;
    }

    private static volatile Metrics instance;
    private long[] lastCpu = new long[5];      // [0]=idle+iowait, [4]=total
    private long lastNetRx, lastNetTx;
    private boolean haveBaseline;

    public static Metrics get() {
        if (instance == null) synchronized (Metrics.class) {
            if (instance == null) instance = new Metrics();
        }
        return instance;
    }

    // latency + service state (set by ASR/TTS/AI/gateway clients)
    private volatile double asrLatMs = -1, ttsLatMs = -1, aiLatMs = -1;
    private volatile String asrState = "idle", ttsState = "idle", aiState = "idle", gwState = "idle";
    private volatile String gwAgent = ""; private volatile int gwAgents, gwOnline;
    private volatile String gwReason = "";
    /** codex conversations the routed machine reported for its history view */
    private volatile int cxSessions;

    public void setAsrLatency(double ms) { asrLatMs = ms; }
    public void setTtsLatency(double ms) { ttsLatMs = ms; }
    public void setAiLatency(double ms)  { aiLatMs = ms; }
    public void setAsrState(String s)    { asrState = s; }
    public void setTtsState(String s)    { ttsState = s; }
    public void setAiState(String s)     { aiState = s; }
    public void setGwState(String s)     { gwState = s; }
    /** the hub's fleet: which agent serves this pen, how many are online */
    public void setGwFleet(String agent, int agents, int online) {
        gwAgent = agent == null ? "" : agent;
        gwAgents = agents; gwOnline = online;
    }
    /** last hub link failure ("ssl: ..."), so "down" on the page says why */
    public void setGwReason(String s)    { gwReason = s == null ? "" : s; }
    public void setCodexSessions(int n)  { cxSessions = n < 0 ? 0 : n; }

    // MCP + echo canceller (report-only)
    private volatile String mcpState = "idle";
    private volatile int mcpTools;
    private volatile String aecMode = "off";
    private volatile boolean aecLocked;
    private volatile double aecCancelDb;
    private volatile int aecShiftMs = -1;

    public void setMcp(String state, int tools)  { mcpState = state; mcpTools = tools; }
    public volatile String aiActivity;
    /** call-mode mic level / learned noise floor / current turn threshold (tuning from the web page) */
    public volatile int callLevel, callFloor, callThreshold;
    public void setCallLevel(int level, int floor, int threshold) {
        callLevel = level; callFloor = floor; callThreshold = threshold;
    }
    public void setAiActivity(String s)          { aiActivity = s; }
    public void setAec(String mode, boolean locked, double db, int shiftMs) {
        aecMode = mode; aecLocked = locked; aecCancelDb = db; aecShiftMs = shiftMs;
    }
    public String mcpState()   { return mcpState; }
    public String asrState()   { return asrState; }
    public String ttsState()   { return ttsState; }
    public String aiState()    { return aiState; }
    public String gwState()    { return gwState; }
    public String gwReason()   { return gwReason; }
    public int mcpTools()      { return mcpTools; }
    public String aecMode()    { return aecMode; }
    public boolean aecLocked() { return aecLocked; }
    public double aecCancelDb(){ return aecCancelDb; }
    public int aecShiftMs()    { return aecShiftMs; }

    public Sample collect(Context ctx) {
        Sample s = new Sample();
        readCpu(s);
        s.gpuMhz = (int) (readIntFile("/sys/class/devfreq/ff400000.gpu/cur_freq") / 1000000);
        readMem(s);
        readDf(s);
        readThermals(s);
        readBattery(ctx, s);
        readNet(s);
        s.asrFirstPartialMs = asrLatMs;
        s.ttsFirstChunkMs = ttsLatMs;
        s.aiFirstTokenMs = aiLatMs;
        s.asrState = asrState; s.ttsState = ttsState; s.aiState = aiState; s.gwState = gwState;
        s.gwAgent = gwAgent; s.gwAgents = gwAgents; s.gwOnline = gwOnline;
        s.gwReason = gwReason; s.cxSessions = cxSessions;
        s.mcpState = mcpState; s.mcpTools = mcpTools;
        s.aecMode = aecMode; s.aecLocked = aecLocked;
        s.aecCancelDb = aecCancelDb; s.aecShiftMs = aecShiftMs;
        return s;
    }

    private void readCpu(Sample s) {
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/stat"))) {
            String line = r.readLine();
            if (line != null) {
                long[] c = statIdleTotal(line);
                if (c != null) {
                    if (lastCpu[4] > 0) {
                        long dt = c[1] - lastCpu[4];
                        long di = c[0] - lastCpu[0];
                        s.cpuTotal = dt > 0 ? (int) (100 * (dt - di) / dt) : 0;
                    }
                    lastCpu[0] = c[0];
                    lastCpu[4] = c[1];
                }
            }
            for (int c = 0; c < 4; c++) {
                line = r.readLine();
                if (line == null || !line.startsWith("cpu" + c)) break;
                long[] it = statIdleTotal(line);
                if (it == null) break;
                if (lastTotalC[c] > 0) {
                    long dt = it[1] - lastTotalC[c];
                    long di = it[0] - lastIdleC[c];
                    s.cpuPct[c] = dt > 0 ? (int) (100 * (dt - di) / dt) : 0;
                }
                lastIdleC[c] = it[0];
                lastTotalC[c] = it[1];
            }
        } catch (Exception e) { Log.w("Metrics", "cpu", e); }
    }
    /** /proc/stat line -> {idle(=idle+iowait), total(=sum of all fields)} or null. */
    private static long[] statIdleTotal(String line) {
        String[] p = line.split("\\s+");
        if (p.length < 5) return null;
        long idle = Long.parseLong(p[4]);
        if (p.length > 5) idle += Long.parseLong(p[5]);
        long total = 0;
        for (int i = 1; i < p.length; i++) total += Long.parseLong(p[i]);
        return new long[]{idle, total};
    }
    private long[] lastIdleC = new long[4], lastTotalC = new long[4];

    private void readMem(Sample s) {
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/meminfo"))) {
            String l;
            while ((l = r.readLine()) != null) {
                if (l.startsWith("MemTotal:"))      s.memTotalKb = kv(l);
                else if (l.startsWith("MemAvailable:")) s.memAvailKb = kv(l);
                else if (l.startsWith("SwapTotal:")) s.swapTotalKb = kv(l);
                else if (l.startsWith("SwapFree:")) s.swapFreeKb = kv(l);
            }
        } catch (Exception e) { Log.w("Metrics", "mem", e); }
    }
    private long kv(String line) { return Long.parseLong(line.split(":")[1].trim().split("\\s+")[0]); }

    private void readDf(Sample s) {
        String[] mts = {"/data", "/system", "/oem"};
        try {
            Process p = new ProcessBuilder("/system/bin/sh", "-c",
                    "df -k /data /system /oem 2>/dev/null").redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new java.io.InputStreamReader(p.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String l; int i = 0;
                while ((l = r.readLine()) != null && i < 3) {
                    if (l.startsWith("Filesystem")) continue;
                    String[] f = l.split("\\s+");
                    if (f.length < 5) continue;
                    s.dataBytes[i] = Long.parseLong(f[1]) * 1024;
                    s.dataFree[i]  = Long.parseLong(f[3]) * 1024;
                    i++;
                }
            }
            p.waitFor();
        } catch (Exception e) { Log.w("Metrics", "df", e); }
    }

    private void readThermals(Sample s) {
        for (int i = 0; i < 3; i++) {
            s.tempType[i] = readStringFile("/sys/class/thermal/thermal_zone" + i + "/type");
            long m = readIntFile("/sys/class/thermal/thermal_zone" + i + "/temp");
            s.tempMilli[i] = (int) m;
        }
    }

    private void readBattery(Context ctx, Sample s) {
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent b = ctx.registerReceiver(null, f);
            if (b == null) return;
            int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int status = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            int plug = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            s.battPct = scale > 0 ? 100 * level / scale : 0;
            if (status == BatteryManager.BATTERY_STATUS_CHARGING) s.battPlugged = "charging";
            else if (status == BatteryManager.BATTERY_STATUS_FULL) s.battPlugged = "full";
            else s.battPlugged = plug == BatteryManager.BATTERY_PLUGGED_AC ? "AC"
                    : plug == BatteryManager.BATTERY_PLUGGED_USB ? "USB"
                    : plug == BatteryManager.BATTERY_PLUGGED_WIRELESS ? "WIRE" : "none";
        } catch (Exception e) { Log.w("Metrics", "batt", e); }
    }

    private void readNet(Sample s) {
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/net/dev"))) {
            String l;
            while ((l = r.readLine()) != null) {
                if (!l.contains("wlan0")) continue;
                String p = l.split(":", 2)[1].trim();
                String[] f = p.split("\\s+");
                long rx = Long.parseLong(f[0]), tx = Long.parseLong(f[8]);
                if (haveBaseline) {
                    s.netRxKb = Math.max(0, (rx - lastNetRx) / 1024);
                    s.netTxKb = Math.max(0, (tx - lastNetTx) / 1024);
                }
                lastNetRx = rx; lastNetTx = tx;
            }
        } catch (Exception e) { Log.w("Metrics", "net", e); }
        haveBaseline = true;
    }

    private static String readStringFile(String path) {
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            String l = r.readLine();
            return l == null ? "" : l.trim();
        } catch (Exception e) { return ""; }
    }

    private static long readIntFile(String path) {
        try {
            return Long.parseLong(readStringFile(path));
        } catch (NumberFormatException e) { return -1; }
    }
}
