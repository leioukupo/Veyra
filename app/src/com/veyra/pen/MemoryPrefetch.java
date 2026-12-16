package com.veyra.pen;

import android.content.Context;
import android.util.Log;

import java.util.List;

import org.json.JSONObject;

/**
 * Reads the Nocturne memory once up front and keeps it in memory so it can be pasted into the
 * system prompt.
 *
 * Why: the persona in ai_system is "你的长期记忆托管于 Nocturne Memory", so every identity or
 * "我之前说过什么" question made the model walk the memory protocol live - system://boot and then
 * core://my_user, i.e. two tool rounds before any answer text exists (measured 2026-12-16:
 * round0 4.2 s + round1 5.6 s, ≈ 10 s of the 21 s turn, for information that almost never changes).
 * Reading it here costs nothing the user waits for: it happens at service start, on config save and
 * in the background whenever the cache is stale.
 *
 * The memory tools stay offered (and are still needed to *write*), the prompt just says the boot
 * memory is already below.
 */
public class MemoryPrefetch {

    /** what Nocturne hands out as "who is this user / who am I" */
    private static final String[] URIS = { "system://boot", "core://my_user" };
    private static final long TTL_MS = 10 * 60 * 1000;
    /** per-uri cap so one oversized memory cannot eat the prompt; the total is what gets injected */
    private static final int CAP_URI = 1100, CAP_TOTAL = 2200;

    private static volatile String text = "";
    /** per-uri copy: a model that insists on re-reading then costs no network round-trip */
    private static final java.util.Map<String, String> perUri =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile long atMs;
    private static volatile boolean running;

    public static String text()       { return text; }
    public static int chars()         { return text.length(); }
    /** -1 = never loaded */
    public static long ageS()         { return atMs == 0 ? -1 : (System.currentTimeMillis() - atMs) / 1000; }
    public static boolean fresh()     { return atMs != 0 && System.currentTimeMillis() - atMs < TTL_MS; }
    /** a refresh is running right now (the first voice turn after a boot races with it) */
    public static boolean inFlight()  { return running; }
    public static void invalidate()   { text = ""; atMs = 0; perUri.clear(); }

    /** the already-read result for "<anything>-read_memory" + {"uri":...}, or null */
    public static String cachedFor(String toolName, String argsJson) {
        if (toolName == null || !toolName.endsWith("read_memory") || !fresh()) return null;
        try {
            String uri = new JSONObject(argsJson == null ? "{}" : argsJson).optString("uri", "");
            String hit = perUri.get(uri);
            return hit != null && !hit.isEmpty() ? hit : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** refresh in the background if the cache is empty or stale (never blocks a voice turn) */
    public static void staleAsync(final Context ctx) {
        if (fresh() || running) return;
        new Thread(() -> refresh(ctx), "mem-prefetch").start();
    }

    public static String refresh(Context ctx) {
        if (running) return text;
        running = true;
        try {
            ConfigStore cfg = ConfigStore.get(ctx);
            if (!cfg.mcpEnabled() || !cfg.memPrefetch()) { text = ""; atMs = System.currentTimeMillis(); return ""; }
            McpClient mcp = new McpClient(ctx);
            List<McpClient.Tool> cat = mcp.catalog(6);
            McpClient.Tool read = null;
            for (McpClient.Tool t : cat)
                if (t.name != null && t.name.endsWith("read_memory")) { read = t; break; }
            if (read == null) {
                Log.i("MemoryPrefetch", "no *-read_memory tool in the catalog, skipping");
                text = ""; atMs = System.currentTimeMillis(); return "";
            }
            StringBuilder sb = new StringBuilder();
            for (String uri : URIS) {
                try {
                    JSONObject args = new JSONObject();
                    args.put("uri", uri);
                    String r = mcp.call(read.url, read.headers, read.token, read.name, args);
                    if (r == null) continue;
                    r = r.trim();
                    if (r.length() > CAP_URI) r = r.substring(0, CAP_URI) + "…";
                    if (!r.isEmpty()) {
                        perUri.put(uri, r);
                        sb.append("## ").append(uri).append('\n').append(r).append('\n');
                    }
                } catch (Exception e) {
                    Log.w("MemoryPrefetch", "read " + uri, e);
                }
            }
            String out = sb.toString().trim();
            if (out.length() > CAP_TOTAL) out = out.substring(0, CAP_TOTAL) + "…";
            text = out;
            atMs = System.currentTimeMillis();
            Log.i("MemoryPrefetch", "prefetched " + out.length() + " chars from " + URIS.length + " uri(s)");
            return out;
        } finally {
            running = false;
        }
    }
}
