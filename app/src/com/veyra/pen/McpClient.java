package com.veyra.pen;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Minimal MCP (Model Context Protocol) client so the AI can call external tools.
 *
 * Transport: "Streamable HTTP" (a single POST per JSON-RPC message, answer is
 * either application/json or text/event-stream). Legacy SSE-only servers are not
 * supported. Protocol version 2025-06-18; we do initialize / tools/list / tools/call.
 *
 * Servers are configured in the web page (name + url + optional headers) and are
 * bridged into the OpenAI-compatible call as plain function tools.
 *
 * MCP endpoints authenticate with a bearer token (the usual scheme): put it in the
 * server's "token" field and every request carries "Authorization: Bearer <token>".
 * An explicit Authorization header in "headers" still wins, so OAuth/API-key schemes
 * stay possible. Tokens never leave the web API unauthenticated (see ConfigStore).
 */
public class McpClient {

    public static final String PROTOCOL_VERSION = "2025-06-18";
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    public static class Tool {
        public final String server;     // configured server name (slug source)
        public final String name;       // tool name as advertised by the server
        public final String callName;   // sanitized name handed to the model
        public final String description;
        public final JSONObject schema; // input schema (may be empty)
        public final String url;        // where to call it
        public final String headers;    // extra request headers (json or "k:v;k:v")
        public final String token;      // bearer token for Authorization: Bearer …

        Tool(String server, String name, String callName, String description,
             JSONObject schema, String url, String headers, String token) {
            this.server = server; this.name = name; this.callName = callName;
            this.description = description; this.schema = schema;
            this.url = url; this.headers = headers; this.token = token;
        }
    }

    private static class Reply {
        JSONObject result;
        String error;
        String session;
    }

    private final Context ctx;
    private final OkHttpClient http = new OkHttpClient.Builder().dns(VeyraDns.get())
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build();
    /** catalog probes must not hold a voice turn hostage: a silent server costs seconds, not minutes */
    private final OkHttpClient quick = new OkHttpClient.Builder().dns(VeyraDns.get())
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .build();
    /** whole-catalog budget; servers past it are skipped until the next turn */
    private static final long CATALOG_BUDGET_MS = 12_000L;

    // url -> session id (a server may answer null, meaning "stateless")
    /**
     * Session ids are scoped to the credential: keeping an old Mcp-Session-Id after the
     * user swapped the token yields the confusing case where tools/list works while
     * tools/call is rejected, so the token is part of the key (oracle-compass does the same).
     */
    private final Map<String, String> sessions = new HashMap<>();
    /** url -> retry-at: a dead server is skipped for a while instead of being re-tried
     *  (and re-timeouted) on every single spoken turn */
    private final Map<String, Long> failures = new HashMap<>();
    private static final long FAILURE_BACKOFF_MS = 30_000L;

    private static String sessKey(String url, String token) {
        String t = token == null ? "" : token.trim();
        return url + "#" + (t.isEmpty() ? 0 : t.hashCode());
    }

    public McpClient(Context ctx) {
        this.ctx = ctx;
    }

    // ---------- config helpers ----------

    /** All configured MCP servers, only the enabled ones. */
    public static JSONArray servers(ConfigStore cfg) {
        JSONArray out = new JSONArray();
        String raw = cfg.mcpServers();
        if (raw == null || raw.trim().isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (o.optBoolean("enabled", true) && !o.optString("url").trim().isEmpty()) out.put(o);
            }
        } catch (Exception ignored) {}
        return out;
    }

    /** drop every cached session (called after the config changed) */
    public void reset() {
        synchronized (sessions) { sessions.clear(); }
        synchronized (failures) { failures.clear(); }
        cachedAt = 0;
        cachedTools = null;
    }

    /**
     * tools/list costs ~2.8 s on an aggregator like mcphub (handshake + 67 schemas), and it
     * used to run on every single voice turn. The catalog only changes with the config,
     * which already calls reset(), so remember it for a while.
     */
    private static final long CATALOG_TTL_MS = 10 * 60 * 1000L;
    private volatile long cachedAt;
    private volatile List<Tool> cachedTools;

    // ---------- public API ----------

    /** Tool catalog of every enabled server. Failed servers are skipped (logged). */
    /**
     * Pull the catalog on a background thread so the first spoken turn does not pay the
     * handshake + tools/list price (a call mode conversation starts the moment the user
     * speaks, and 2-3 s of tool discovery is very audible there).
     */
    public void warmup() {
        final ConfigStore cfg = ConfigStore.get(ctx);
        if (!cfg.mcpEnabled()) return;
        WARMUP.execute(() -> {
            try {
                Log.i("McpClient", "warmup tools=" + catalog(6).size());
            } catch (Exception e) {
                Log.w("McpClient", "warmup", e);
            }
        });
    }

    private static final ExecutorService WARMUP = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mcp-warmup");
        t.setDaemon(true);
        return t;
    });

    public List<Tool> catalog(int maxServers) {
        List<Tool> cached = cachedTools;
        long age = System.currentTimeMillis() - cachedAt;
        if (cached != null && cachedAt != 0 && age < CATALOG_TTL_MS) return cached;
        List<Tool> out = new ArrayList<>();
        JSONArray servers = servers(ConfigStore.get(ctx));
        long deadline = System.currentTimeMillis() + CATALOG_BUDGET_MS;
        int n = 0;
        for (int i = 0; i < servers.length() && n < maxServers; i++) {
            if (System.currentTimeMillis() > deadline) {
                Log.w("McpClient", "catalog budget spent, skipping the remaining server(s)");
                break;
            }
            JSONObject s = servers.optJSONObject(i);
            if (s == null) continue;
            String name = s.optString("name", "mcp" + n);
            String url = s.optString("url").trim();
            String hdrs = s.optString("headers", "");
            String tok = s.optString("token", "");
            Long retryAt;
            synchronized (failures) { retryAt = failures.get(url); }
            if (retryAt != null && System.currentTimeMillis() < retryAt) {
                Log.i("McpClient", "skipping " + name + " (failed " + (retryAt - System.currentTimeMillis())
                        + "ms ago)");
                continue;
            }
            try {
                JSONArray tools = listTools(quick, url, hdrs, tok);
                JSONArray dis = s.optJSONArray("disabled");
                for (int t = 0; t < tools.length(); t++) {
                    JSONObject to = tools.optJSONObject(t);
                    if (to == null) continue;
                    String tn = to.optString("name");
                    if (tn.isEmpty()) continue;
                    if (isDisabled(dis, tn)) continue;   // per-tool switch from the web page
                    out.add(new Tool(name, tn, callName(name, tn),
                            to.optString("description", ""),
                            to.optJSONObject("inputSchema"), url, hdrs, tok));
                }
                n++;
            } catch (Exception e) {
                Log.w("McpClient", "tools/list " + url, e);
                synchronized (failures) { failures.put(url, System.currentTimeMillis() + FAILURE_BACKOFF_MS); }
            }
        }
        // a half-failed catalog must not be remembered for ten minutes
        if (!out.isEmpty()) { cachedTools = out; cachedAt = System.currentTimeMillis(); }
        // the MCP dot answers "is the tooling alive?", not "was a tool just called"
        if (ConfigStore.get(ctx).mcpEnabled())
            Metrics.get().setMcp(out.isEmpty() ? "down" : "up", out.size());
        return out;
    }

    static boolean isDisabled(JSONArray disabled, String toolName) {
        if (disabled == null) return false;
        for (int i = 0; i < disabled.length(); i++)
            if (toolName.equals(disabled.optString(i))) return true;
        return false;
    }

    /** Execute one tool call, returning plain text for the model. */
    public String call(String url, String headersJson, String token, String tool, JSONObject args) throws Exception {
        JSONObject p = new JSONObject();
        p.put("name", tool);
        p.put("arguments", args == null ? new JSONObject() : args);
        Reply r = rpc(url, headersJson, token, "tools/call", p);
        if (r.error != null) throw new Exception(r.error);
        JSONObject res = r.result;
        if (res == null) return "";
        StringBuilder sb = new StringBuilder();
        JSONArray content = res.optJSONArray("content");
        if (content != null) {
            for (int i = 0; i < content.length(); i++) {
                JSONObject c = content.optJSONObject(i);
                if (c == null) continue;
                if (c.has("text")) sb.append(c.optString("text"));
                else sb.append(c.toString());
                sb.append('\n');
            }
        }
        if (res.optBoolean("isError")) sb.insert(0, "ERROR: ");
        String out = sb.toString().trim();
        return out.length() > 6000 ? out.substring(0, 6000) + "…(truncated)" : out;
    }

    public JSONArray listTools(String url, String headersJson) throws Exception {
        return listTools(url, headersJson, "");
    }

    public JSONArray listTools(String url, String headersJson, String token) throws Exception {
        return listTools(http, url, headersJson, token);
    }

    public JSONArray listTools(OkHttpClient agent, String url, String headersJson, String token) throws Exception {
        Reply r = rpc(agent, url, headersJson, token, "tools/list", new JSONObject());
        if (r.error != null) throw new Exception(r.error);
        JSONArray t = r.result == null ? null : r.result.optJSONArray("tools");
        return t == null ? new JSONArray() : t;
    }

    /** One-shot connect test used by the web page ("MCP 测试"). */
    public JSONObject probe(JSONObject server) {
        long t0 = System.currentTimeMillis();
        JSONObject r = new JSONObject();
        String url = server.optString("url").trim();
        try {
            if (url.isEmpty()) return r.put("ok", false).put("detail", "URL 为空");
            JSONArray tools = listTools(url, server.optString("headers", ""),
                    server.optString("token", ""));
            JSONArray names = new JSONArray();
            JSONObject first = tools.optJSONObject(0);
            for (int i = 0; i < tools.length() && i < 12; i++) {
                JSONObject tt = tools.optJSONObject(i);
                if (tt != null) names.put(tt.optString("name"));
            }
            if (first == null) names = new JSONArray();
            r.put("ok", true)
             .put("ms", System.currentTimeMillis() - t0)
             .put("tools", tools.length())
             .put("names", names)
             .put("detail", "握手 + tools/list ok");
        } catch (Exception e) {
            try {
                r.put("ok", false).put("ms", System.currentTimeMillis() - t0)
                 .put("detail", e.getClass().getSimpleName() + ": " + e.getMessage());
            } catch (Exception ignored) {}
        }
        return r;
    }

    // ---------- JSON-RPC over streamable HTTP ----------

    private Reply rpc(String url, String headersJson, String token, String method, JSONObject params) throws Exception {
        return rpc(http, url, headersJson, token, method, params);
    }

    private Reply rpc(OkHttpClient agent, String url, String headersJson, String token,
                      String method, JSONObject params) throws Exception {
        String key = sessKey(url, token);
        String session;
        synchronized (sessions) { session = sessions.get(key); }
        if (session == null) {
            // streamable-HTTP servers reject every call before the handshake
            // ("No valid session ID provided"), so initialize first, once per url
            handshake(agent, url, headersJson, token);
            synchronized (sessions) { session = sessions.get(key); }
        }
        int id = nextId();
        JSONObject payload = new JSONObject();
        payload.put("jsonrpc", "2.0");
        payload.put("id", id);
        payload.put("method", method);
        payload.put("params", params);

        Reply r = post(agent, url, headersJson, token, payload.toString(), session);
        if (r.error != null && session != null
                && (r.error.contains("session") || r.error.contains("-32000"))) {
            // stale session id: re-handshake once
            synchronized (sessions) { sessions.remove(key); }
            handshake(agent, url, headersJson, token);
            synchronized (sessions) { session = sessions.get(key); }
            r = post(agent, url, headersJson, token, payload.toString(), session);
        }
        return r;
    }

    private Reply post(OkHttpClient agent, String url, String headersJson, String token,
                       String body, String session) throws Exception {
        Request.Builder rb = new Request.Builder()
                .url(url)
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .post(RequestBody.create(JSON, body));
        if (session != null && !session.isEmpty()) rb.header("Mcp-Session-Id", session);
        String tok = token == null ? "" : token.trim();
        // a masked placeholder must never go out on the wire
        if (!tok.isEmpty() && !ConfigStore.isRedacted(tok)) rb.header("Authorization", "Bearer " + tok);
        applyHeaders(rb, headersJson);

        Reply out = new Reply();
        try (Response resp = agent.newCall(rb.build()).execute()) {
            String sid = resp.header("Mcp-Session-Id", null);
            if (sid != null && !sid.isEmpty()) {
                out.session = sid;
                synchronized (sessions) { sessions.put(sessKey(url, token), sid); }
            }
            String ct = resp.header("Content-Type", "");
            String text = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                out.error = "HTTP " + resp.code() + " " + abbrev(text, 160);
                return out;
            }
            JSONObject o;
            try {
                o = parseBody(text, ct);
            } catch (Exception e) {
                out.error = "响应不是 JSON-RPC：" + abbrev(text, 140);
                return out;
            }
            if (o.length() == 0) return out;   // 202/204 style empty reply (notifications)
            if (o.has("error")) {
                JSONObject e = o.optJSONObject("error");
                out.error = "MCP " + (e == null ? o.optString("error")
                        : e.optInt("code") + " " + e.optString("message"));
                return out;
            }
            out.result = o.optJSONObject("result");
            if (out.result == null && !o.has("jsonrpc")) {
                // a proxy that forwards the payload without the jsonrpc envelope
                out.result = o;
            }
        }
        return out;
    }

    /** initialize + notifications/initialized; remembers the session id. */
    public void handshake(String url, String headersJson, String token) throws Exception {
        handshake(http, url, headersJson, token);
    }

    public void handshake(OkHttpClient agent, String url, String headersJson, String token) throws Exception {
        JSONObject who = new JSONObject();
        who.put("name", "veyra-pen");
        who.put("version", "1.0");
        JSONObject p = new JSONObject();
        p.put("protocolVersion", PROTOCOL_VERSION);
        p.put("capabilities", new JSONObject());
        p.put("clientInfo", who);
        Reply r = post(agent, url, headersJson, token, rpcPayload("initialize", p), null);
        if (r.error != null) throw new Exception("MCP initialize: " + r.error);
        String sid = r.session;
        if (sid == null) {
            // stateless server: remember "handshaked" so we don't re-initialize per call
            synchronized (sessions) { sessions.put(sessKey(url, token), ""); }
        }
        // notifications/initialized (no id); servers may not require it
        try {
            JSONObject n = new JSONObject();
            n.put("jsonrpc", "2.0");
            n.put("method", "notifications/initialized");
            n.put("params", new JSONObject());
            post(agent, url, headersJson, token, n.toString(), sid);
        } catch (Exception ignored) {}
    }

    private static String rpcPayload(String method, JSONObject params) throws Exception {
        JSONObject o = new JSONObject();
        o.put("jsonrpc", "2.0");
        o.put("id", nextId());
        o.put("method", method);
        o.put("params", params);
        return o.toString();
    }

    /** Accept plain "key: value" pairs or a JSON object of headers. */
    static void applyHeaders(Request.Builder rb, String headersJson) {
        if (headersJson == null) return;
        String t = headersJson.trim();
        if (t.isEmpty()) return;
        try {
            if (t.startsWith("{")) {
                JSONObject o = new JSONObject(t);
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    rb.header(k, o.optString(k));
                }
            } else {
                for (String line : t.split("[;\\n]")) {
                    int c = line.indexOf(':');
                    if (c > 0) rb.header(line.substring(0, c).trim(), line.substring(c + 1).trim());
                }
            }
        } catch (Exception ignored) {}
    }

    /**
     * streamable-HTTP answers are either application/json or text/event-stream, and some
     * gateways claim json while actually sending SSE frames - so sniff the body too. One SSE
     * event may spread its payload over several "data:" lines, which the old "take the last
     * data: line" rule silently truncated into broken JSON (oracle-compass parses per event).
     * The last JSON-RPC object in the stream is the answer; earlier ones are notifications.
     */
    static JSONObject parseBody(String body, String contentType) throws Exception {
        String s = body == null ? "" : body.trim();
        if (s.isEmpty()) return new JSONObject();
        boolean sse = (contentType != null
                && contentType.toLowerCase(Locale.US).contains("text/event-stream"))
                || s.startsWith("event:") || s.startsWith("data:");
        if (!sse) {
            Object root = new JSONTokener(s).nextValue();
            if (root instanceof JSONObject) return (JSONObject) root;
            JSONObject wrapper = new JSONObject();
            wrapper.put("result", root);
            return wrapper;
        }
        JSONObject last = null;
        StringBuilder data = new StringBuilder();
        for (String line : s.split("\r?\n")) {
            if (line.startsWith("data:")) {
                String d = line.substring(5).trim();
                if (!d.isEmpty() && !d.equals("[DONE]")) {
                    if (data.length() > 0) data.append('\n');
                    data.append(d);
                }
            } else if (line.trim().isEmpty() && data.length() > 0) {
                JSONObject o = tryJson(data.toString());
                if (o != null) last = o;
                data.setLength(0);
            }
        }
        if (data.length() > 0) {
            JSONObject o = tryJson(data.toString());
            if (o != null) last = o;
        }
        return last == null ? new JSONObject() : last;
    }

    private static JSONObject tryJson(String s) {
        try {
            Object v = new JSONTokener(s).nextValue();
            if (v instanceof JSONObject) return (JSONObject) v;
        } catch (Exception ignored) {}
        return null;
    }

    /** json-rpc ids must be unique per connection; a clock-based id can collide. */
    private static int rpcId;
    private static synchronized int nextId() {
        rpcId = rpcId >= 1_000_000 ? 1 : rpcId + 1;
        return rpcId;
    }

    /** OpenAI function names must match ^[a-zA-Z0-9_-]{1,64}$. */
    static String callName(String server, String tool) {
        String s = slug(server) + "__" + slug(tool);
        if (s.length() > 64) s = s.substring(0, 64);
        return s;
    }

    private static String slug(String raw) {
        String s = raw == null ? "" : raw.trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-') sb.append(c);
            else sb.append('_');
        }
        String out = sb.toString();
        return out.isEmpty() ? "mcp" : out;
    }

    private static String abbrev(String s, int n) {
        if (s == null) return "";
        s = s.replace('\n', ' ').trim();
        return s.length() > n ? s.substring(0, n) + "…" : s;
    }
}
