package com.veyra.pen;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * Minimal single-file HTTP server for the config/monitor page.
 * Optional HTTP Basic auth (user "veyra" + config password) because the page is now
 * reachable through the frp tunnel, not only from the LAN.
 * One thread per connection; keep-alive supported.
 */
public class WebServer {

    private static final OkHttpClient HTTP = new OkHttpClient.Builder().dns(VeyraDns.get())
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build();

    private final Context ctx;
    private final Runnable onConfigSaved;
    private volatile AiClient ai;
    private volatile TtsEngine tts;
    private volatile CoreService core;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile ServerSocket server;
    private volatile boolean running;
    private volatile int port;

    /** lets /api/ask run a throwaway round through the live client (MCP included) */
    public void setAi(AiClient client) { this.ai = client; }

    /** lets /api/chat run a full conversation round through the service pipeline
     *  (history + pen screen + optional TTS), not just a bare model call */
    public void setCore(CoreService service) { this.core = service; }

    /** lets /api/speak push text straight through the live TTS engine */
    public void setTts(TtsEngine engine) { this.tts = engine; }

    /** the mic link, only so the metrics can say whether call mode is live */
    public void setAsr(AsrLink link) { this.asr = link; }

    private AsrLink asr;

    private boolean callActive() { AsrLink a = asr; return a != null && a.isCallMode(); }

    public WebServer(Context ctx, Runnable onConfigSaved) {
        this.ctx = ctx;
        this.onConfigSaved = onConfigSaved;
    }

    public int getPort() { return port; }

    public synchronized boolean start(int port) {
        if (running) return true;
        this.port = port;
        try {
            server = new ServerSocket();
            server.bind(new InetSocketAddress(port), 16);
        } catch (IOException e) {
            Log.e("WebServer", "bind " + port + " failed", e);
            return false;
        }
        running = true;
        pool.execute(this::acceptLoop);
        Log.i("WebServer", "listening on " + port);
        return true;
    }

    public synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        pool.shutdownNow();
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket s = server.accept();
                pool.execute(() -> {
                    try {
                        s.setSoTimeout(60000);
                        handle(s);
                    } catch (Exception e) {
                        Log.w("WebServer", "conn", e);
                    } finally {
                        try { s.close(); } catch (IOException ignored) {}
                    }
                });
            } catch (IOException e) {
                if (running) Log.w("WebServer", "accept", e);
            }
        }
    }

    // ---------------- request handling ----------------

    private void handle(Socket s) throws IOException {
        BufferedInputStream in = new BufferedInputStream(s.getInputStream());
        String line = readLine(in);
        if (line == null) return;
        String[] parts = line.split(" ");
        if (parts.length < 2) return;
        String method = parts[0];
        String path = parts[1];

        // headers
        Map<String, String> hdrs = new java.util.HashMap<>();
        String h;
        while ((h = readLine(in)) != null && !h.isEmpty()) {
            int c = h.indexOf(':');
            if (c > 0) hdrs.put(h.substring(0, c).trim().toLowerCase(), h.substring(c + 1).trim());
        }
        String body = "";
        int len = parseInt(hdrs.get("content-length"));
        if (len > 0) {
            byte[] buf = new byte[Math.min(len, 1 << 20)];
            int got = 0;
            while (got < len) {
                int n = in.read(buf, got, len - got);
                if (n < 0) break;
                got += n;
            }
            body = new String(buf, 0, got, StandardCharsets.UTF_8);
        }

        String pass = ConfigStore.get(ctx).webPass();
        boolean authed = !pass.isEmpty() && authorized(hdrs.get("authorization"), pass);
        if (!pass.isEmpty() && !authed) {
            Response r = new Response(401, "text/plain",
                    "需要访问密码（用户名 veyra；密码在 Web 页“访问密码”里设置，留空即关闭鉴权）");
            r.wwwAuth = "Basic realm=\"Veyra TS500\"";
            writeResponse(s, r, null);
            return;
        }

        Response r = route(method, path, body, authed);
        writeResponse(s, r, "connection".equals(hdrs.get("connection")) ? hdrs.get("connection") : null);
    }

    /** HTTP Basic: fixed user "veyra", password from config, compared without early exit. */
    private static boolean authorized(String header, String want) {
        if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) return false;
        try {
            String dec = new String(Base64.decode(header.substring(6).trim(), Base64.DEFAULT),
                    StandardCharsets.ISO_8859_1);
            int c = dec.indexOf(':');
            if (c < 0) return false;
            byte[] a = dec.substring(c + 1).getBytes(StandardCharsets.UTF_8);
            byte[] b = want.getBytes(StandardCharsets.UTF_8);
            if (a.length != b.length) return false;
            int diff = 0;
            for (int i = 0; i < a.length; i++) diff |= a[i] ^ b[i];
            return diff == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static class Response {
        int status;
        String mime;
        String body;
        boolean keepAlive;
        String wwwAuth;
        Response(int status, String mime, String body) {
            this.status = status; this.mime = mime; this.body = body; this.keepAlive = true;
        }
    }

    private void writeResponse(Socket s, Response r, String connHdr) throws IOException {
        if (connHdr != null && "close".equalsIgnoreCase(connHdr)) r.keepAlive = false;
        byte[] data = r.body.getBytes(StandardCharsets.UTF_8);
        OutputStream out = s.getOutputStream();
        String reason = r.status == 200 ? "OK" : r.status == 401 ? "Unauthorized"
                : r.status == 404 ? "Not Found" : "Internal Error";
        String head = "HTTP/1.1 " + r.status + " " + reason + "\r\n"
                + "Content-Type: " + r.mime + "; charset=utf-8\r\n"
                + "Content-Length: " + data.length + "\r\n"
                // the page is a live console: a cached copy hides every deploy
                + "Cache-Control: no-store\r\n"
                + "Connection: " + (r.keepAlive ? "keep-alive" : "close") + "\r\n"
                + (r.wwwAuth == null ? "" : "WWW-Authenticate: " + r.wwwAuth + "\r\n")
                + "\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.flush();
    }

    /** @param authed true when the request passed HTTP Basic; gates secret readback. */
    private Response route(String method, String path, String body, boolean authed) {
        try {
            if (method.equals("GET") && path.equals("/"))
                return new Response(200, "text/html", loadIndex());
            if (method.equals("GET") && path.equals("/api/config"))
                return json(ConfigStore.get(ctx).toJson(authed));
            if (method.equals("POST") && path.equals("/api/config")) {
                JSONObject o = new JSONObject(body);
                ConfigStore cfg = ConfigStore.get(ctx);
                for (String k : new String[]{"asr_base", "tts_base", "ai_base", "ai_model",
                        "ai_key", "gateway_base", "gateway_token", "gateway_agent",
                        "dns_override",
                        "tts_voice", "tts_speed", "auto_tts", "web_port",
                        "web_pass",
                        "ai_api", "ai_stream", "ai_reasoning", "ai_system",
                        "asr_mode", "tts_mode", "asr_model", "tts_model",
                        "mcp_enabled", "mcp_servers", "mcp_max_calls",
                        "aec_mode", "asr_source", "asr_preroll_ms", "asr_vad_ms",
                        "asr_agc", "asr_capture", "mic_warm", "mic_path",
                        "call_mode", "call_vad_ms", "call_barge_ms"})
                    if (o.has(k)) {
                        String v = o.optString(k);
                        // the page echoes REDACTED back when it never saw the real
                        // value: keep the stored secret instead of clobbering it
                        if (ConfigStore.isSecret(k) && ConfigStore.isRedacted(v)) continue;
                        if (k.equals("mcp_servers")) v = ConfigStore.mergeMcpSecrets(v, cfg.mcpServers());
                        cfg.set(k, v);
                    }
                if (onConfigSaved != null) onConfigSaved.run();
                return json(cfg.toJson(authed));
            }
            if (method.equals("GET") && path.equals("/api/metrics"))
                return json(metricsJson());
            if (method.equals("POST") && path.startsWith("/api/test/"))
                return json(runTest(path.substring("/api/test/".length())));
            if (method.equals("POST") && path.equals("/api/audio_test")) {
                // rate/ch are settable so the page can compare input profiles: on this unit
                // every rate from 8k to 48k and mono/stereo all carry real mic audio
                // (measured 2026-12-16), so the defaults stay at 16k/2
                JSONObject q = body == null || body.isEmpty() ? new JSONObject() : new JSONObject(body);
                int rate = q.optInt("rate", 16000);
                int ch = q.optInt("ch", 2);
                int ms = Math.max(500, Math.min(5000, q.optInt("ms", 3000)));
                return json(MicProbe.probe(ctx, rate, ch, ms));
            }
            if (method.equals("POST") && path.equals("/api/models"))
                return json(fetchModels(body));
            if (method.equals("POST") && path.equals("/api/voices"))
                return json(fetchVoices(body));
            if (method.equals("POST") && path.equals("/api/echo_test"))
                return json(echoTest(body));
            if (method.equals("POST") && path.equals("/api/ask"))
                return json(askDebug(body));
            if (method.equals("POST") && path.equals("/api/mcp_tools"))
                return json(mcpTools(body));
            if (method.equals("POST") && path.equals("/api/chat"))
                return json(chatWeb(body));
            if (method.equals("POST") && path.equals("/api/call"))
                return json(callDebug(body));
            if (method.equals("POST") && path.equals("/api/speak"))
                return json(speakNow(body));
            if (method.equals("POST") && path.equals("/api/codex"))
                return json(codexSend(body));
            if (method.equals("POST") && path.equals("/api/codex/sessions"))
                return coreSessions(body);
            if (method.equals("POST") && path.equals("/api/codex/session"))
                return coreSession(body);
            if (method.equals("POST") && path.equals("/api/codex/archive"))
                return coreSessionOp(body, "archive");
            if (method.equals("POST") && path.equals("/api/codex/delete"))
                return coreSessionOp(body, "delete");
            if (method.equals("POST") && path.equals("/api/history_clear"))
                return json(clearHistory());
            if (method.equals("GET") && path.equals("/api/history"))
                return json(historyLog());
            if (method.equals("GET") && path.equals("/api/hub/agents"))
                return json(hubAgents());
            if (method.equals("POST") && path.equals("/api/hub/pin"))
                return json(hubAct(body, "/api/pin"));
            if (method.equals("POST") && path.equals("/api/hub/reject"))
                return json(hubAct(body, "/api/pending_reject"));
            if (method.equals("POST") && path.equals("/api/hub/unpin"))
                return json(hubAct(body, "/api/unpin"));
            if (method.equals("POST") && path.equals("/api/hub/select"))
                return json(hubPick(body));
            if (method.equals("POST") && path.equals("/api/hub/forget"))
                return json(hubAct(body, "/api/forget"));
            if (method.equals("GET") && path.equals("/api/frpc"))
                return json(frpcGet());
            if (method.equals("POST") && path.equals("/api/frpc"))
                return json(frpcPost(body));
            if (method.equals("GET") && (path.equals("/favicon.ico")))
                return new Response(200, "image/x-icon", "");
            return new Response(404, "text/plain", "not found");
        } catch (final Exception e) {
            Log.e("WebServer", "route " + path, e);
            return new Response(500, "text/plain", "error: " + e);
        }
    }

    // ---------------- codex history on the machine ----------------

    /** POST /api/codex/sessions: the conversations codex already has on that box. */
    private Response coreSessions(String body) throws Exception {
        CoreService c = core;
        if (c == null) return json(new JSONObject().put("ok", false).put("error", "服务未就绪"));
        return json(new JSONObject(c.webSessions()));
    }

    /** POST /api/codex/session {key, skip}: open a conversation, or the next window. */
    private Response coreSession(String body) throws Exception {
        CoreService c = core;
        if (c == null) return json(new JSONObject().put("ok", false).put("error", "服务未就绪"));
        JSONObject b = new JSONObject(body == null ? "{}" : body);
        return json(new JSONObject(c.webSession(b.optString("key"), b.optInt("skip", 0))));
    }

    /** POST /api/codex/archive | /api/codex/delete {key}: act on that machine. */
    private Response coreSessionOp(String body, String action) throws Exception {
        CoreService c = core;
        if (c == null) return json(new JSONObject().put("ok", false).put("error", "服务未就绪"));
        String key = new JSONObject(body == null ? "{}" : body).optString("key");
        return json(new JSONObject(c.webSessionOp(action, key)));
    }

    // ---------------- transcript + hub machines ----------------

    /**
     * GET /api/history: every exchange this pen has had -- spoken turns, web turns
     * and codex rounds -- which is what the pen's pull-down drawer shows. The model
     * only keeps the last few rounds as context; the transcript keeps a hundred.
     */
    private JSONObject historyLog() throws Exception {
        JSONArray arr = new JSONArray();
        for (String[] h : AiClient.staticLog()) {
            JSONObject o = new JSONObject();
            o.put("role", h[0]);
            o.put("text", h[1]);
            o.put("tag", h.length > 2 ? h[2] : "");
            o.put("ts", h.length > 3 ? parseTs(h[3]) : 0L);
            arr.put(o);
        }
        JSONObject r = new JSONObject();
        r.put("ok", true);
        r.put("log", arr);
        return r;
    }

    private static long parseTs(String s) {
        try { return Long.parseLong(s); } catch (Exception e) { return 0L; }
    }

    /**
     * GET /api/hub/agents: the fleet as the hub describes it right now. The WS copy
     * is only pushed on events, so its "离线（ns 前）" ages and anything that
     * happened while this pen was disconnected stays invisible -- approve/unpin/forget
     * then look like a dead button. Ask the hub over HTTP first and fall back to the
     * pushed copy only when that request fails.
     */
    private JSONObject hubAgents() throws Exception {
        CoreService c = core;
        JSONObject r = new JSONObject();
        if (c == null) {
            r.put("ok", false);
            r.put("error", "服务未就绪");
            return r;
        }
        try {
            JSONObject live = new JSONObject(c.hubApi("/api/agents"));
            if (live.has("agents")) {
                r.put("ok", true);
                r.put("source", "http");
                r.put("agents", live.optJSONArray("agents"));
                r.put("pending", live.optJSONArray("pending"));
                r.put("enrolment", live.optString("enrolment"));
                r.put("agent", c.hubAgentName());
                return r;
            }
            if (live.has("error")) r.put("error", live.optString("error"));
        } catch (Exception ignored) { /* fall through to the pushed copy */ }
        JSONObject cached = new JSONObject(c.hubFleetJson());
        r.put("ok", cached.optInt("up", 0) == 1
                || cached.optJSONArray("agents").length() > 0
                || cached.optJSONArray("pending").length() > 0);
        r.put("source", "ws");
        r.put("agents", cached.optJSONArray("agents"));
        r.put("pending", cached.optJSONArray("pending"));
        r.put("agent", cached.optString("agent"));
        return r;
    }

    /**
     * POST /api/hub/select {agent}: drive one machine of the fleet. This is a WS
     * command (the hub routes every later run to that agent), and it is persisted
     * as gateway_agent so a reconnect lands on the same machine.
     */
    private JSONObject hubPick(String body) throws Exception {
        CoreService c = core;
        JSONObject r = new JSONObject();
        if (c == null) return r.put("ok", false).put("error", "服务未就绪");
        String agent = new JSONObject(body == null ? "{}" : body).optString("agent");
        ConfigStore.get(ctx).set("gateway_agent", agent);
        c.hubSelect(agent);
        return r.put("ok", true).put("agent", agent);
    }

    /** POST /api/hub/pin|reject|unpin {agent_id}: approve or revoke a codex box. */
    private JSONObject hubAct(String body, String api) throws Exception {
        CoreService c = core;
        if (c == null) return new JSONObject().put("ok", false).put("error", "服务未就绪");
        String id = new JSONObject(body == null ? "{}" : body).optString("agent_id");
        if (id.isEmpty()) return new JSONObject().put("ok", false).put("error", "缺 agent_id");
        try {
            id = java.net.URLEncoder.encode(id, "utf-8");
        } catch (Exception ignored) {}
        JSONObject r = new JSONObject(c.hubApi(api + "?agent_id=" + id));
        Log.i("WebServer", "hubAct " + api + " " + id + " -> " + r);
        // the page redraws the fleet straight after this: refresh the pushed copy too,
        // so the chip, the metrics and the table all agree with the hub
        if (r.optBoolean("ok")) c.hubRefreshFleet();
        return r;
    }

    // ---------------- payload ----------------

    /**
     * POST /api/codex {text}: hand an instruction to the codex hub -- the same
     * route a spoken request takes on the pen's Codex page. The answer streams to
     * the pen screen (and back through /api/metrics), so this only reports whether
     * the hub was reachable enough to accept the send.
     */
    private JSONObject codexSend(String body) {
        JSONObject r = new JSONObject();
        try {
            String text = (body == null || body.isEmpty()) ? "" : new JSONObject(body).optString("text", "");
            if (text.trim().isEmpty()) return r.put("ok", false).put("detail", "text 为空");
            if (ConfigStore.get(ctx).gatewayBase().isEmpty())
                return r.put("ok", false).put("detail", "Hub 地址未填写");
            UiHub.cmdGwRun(text.trim());
            r.put("ok", true).put("chars", text.trim().length())
             .put("detail", "已送出，结果在笔上 Codex 页滚动显示");
        } catch (Exception e) {
            try { r.put("ok", false).put("detail", String.valueOf(e)); } catch (Exception ignored) {}
        }
        return r;
    }

    /**
     * POST /api/speak {text}: read text aloud on the pen (empty text replays the last
     * answer). Lets you hear the TTS path from the other side of the frp tunnel.
     */
    private JSONObject speakNow(String body) {
        JSONObject r = new JSONObject();
        try {
            String text = (body == null || body.isEmpty()) ? "" : new JSONObject(body).optString("text", "");
            TtsEngine t = tts;
            if (t == null) return r.put("ok", false).put("detail", "TTS 引擎未就绪");
            if (ConfigStore.get(ctx).ttsBase().isEmpty())
                return r.put("ok", false).put("detail", "TTS 服务地址为空");
            if (text.trim().isEmpty()) { t.replay(); return r.put("ok", true).put("detail", "重播上一条"); }
            t.speak(text);
            return r.put("ok", true).put("detail", "开始播报");
        } catch (Exception e) {
            try { r.put("ok", false).put("detail", "播报失败: " + e); } catch (Exception ignored) {}
            return r;
        }
    }

    private JSONObject metricsJson() {
        Metrics.Sample s = Metrics.get().collect(ctx);
        JSONObject o = new JSONObject();
        try {
            org.json.JSONArray cpu = new org.json.JSONArray();
            for (int v : s.cpuPct) cpu.put(v);
            o.put("cpu", cpu);
            o.put("cpu_total", s.cpuTotal);
            o.put("gpu_mhz", s.gpuMhz);
            o.put("mem_total_kb", s.memTotalKb);
            o.put("mem_avail_kb", s.memAvailKb);
            o.put("swap_total_kb", s.swapTotalKb);
            o.put("swap_free_kb", s.swapFreeKb);
            org.json.JSONArray ds = new org.json.JSONArray(), df = new org.json.JSONArray();
            for (int i = 0; i < 3; i++) { ds.put(s.dataBytes[i]); df.put(s.dataFree[i]); }
            o.put("data_bytes", ds);
            o.put("data_free", df);
            o.put("temp_milli", new org.json.JSONArray(java.util.Arrays.asList(
                    s.tempMilli[0], s.tempMilli[1], s.tempMilli[2])));
            o.put("temp_type", new org.json.JSONArray(java.util.Arrays.asList(
                    s.tempType[0], s.tempType[1], s.tempType[2])));
            o.put("batt_pct", s.battPct);
            o.put("batt_plugged", s.battPlugged);
            o.put("net_rx_kb", s.netRxKb);
            o.put("net_tx_kb", s.netTxKb);
            o.put("lat_asr_ms", s.asrFirstPartialMs);
            o.put("lat_tts_ms", s.ttsFirstChunkMs);
            o.put("lat_ai_ms", s.aiFirstTokenMs);
            o.put("st_asr", mapState(s.asrState));
            o.put("st_tts", mapState(s.ttsState));
            o.put("st_ai", mapState(s.aiState));
            o.put("st_gw", mapState(s.gwState));
            o.put("gw_agent", s.gwAgent);
            o.put("gw_agents", s.gwAgents);
            o.put("gw_online", s.gwOnline);
            o.put("gw_reason", s.gwReason);
            o.put("cx_sessions", s.cxSessions);
            o.put("st_mcp", mapState(s.mcpState));
            // call mode is a property of the mic, not of the ASR socket
            o.put("st_call", callActive() ? "on" : "off");
            o.put("mcp_tools", s.mcpTools);
            JSONObject aec = new JSONObject();
            // mode is the *configured* setting; the sample only carries the last measurement
            aec.put("mode", ConfigStore.get(ctx).aecMode()).put("locked", s.aecLocked)
                .put("cancel_db", (double) Math.round(s.aecCancelDb * 10) / 10)
                .put("delay_ms", s.aecShiftMs);
            o.put("aec", aec);
            Metrics m = Metrics.get();
            String act = m.aiActivity;
            if (act != null) o.put("ai_activity", act);
            o.put("call_level", m.callLevel);
            o.put("call_floor", m.callFloor);
            o.put("call_threshold", m.callThreshold);
        } catch (org.json.JSONException ignored) {}
        return o;
    }

    private static String mapState(String st) {
        if (st == null) return "idle";
        if (st.equals("up") || st.equals("speaking") || st.equals("thinking")) return "up";
        if (st.equals("down")) return "down";
        return "idle";
    }

    private static int parseInt(String v) {
        try { return v == null ? 0 : Integer.parseInt(v); } catch (NumberFormatException e) { return 0; }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') buf.write(c);
        }
        if (c == -1 && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static String readAll(InputStream in) throws IOException {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        int ch;
        while ((ch = r.read()) != -1) sb.append((char) ch);
        return sb.toString();
    }

    private String loadIndex() {
        try (InputStream in = ctx.getResources().openRawResource(R.raw.index)) {
            return readAll(in);
        } catch (Exception e) {
            return "<html><body>index.html missing</body></html>";
        }
    }

    private static Response json(JSONObject o) {
        return new Response(200, "application/json", o.toString());
    }

    private static String abbrev(String s) {
        if (s == null) return "";
        s = s.replace('\n', ' ');
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }

    // ---------------- frpc (PassNAT tunnel) config bridge ----------------

    /**
     * The pen runs frpc as root (/system/etc/init/frpc.rc -> frpc-loop.sh). This app is
     * untrusted_app, so it cannot touch /data/local/tmp: the watcher mirrors the live
     * config into getFilesDir()/frp/frpc.view.toml (+ frpc.status) and picks up whatever
     * the page writes into frpc.pending.toml, verifies it with `frpc verify`, then applies
     * it and restarts the tunnel.
     */
    private File frpDir() {
        File d = new File(ctx.getFilesDir(), "frp");
        if (!d.exists() && !d.mkdirs()) Log.w("WebServer", "mkdir " + d + " failed");
        return d;
    }

    private JSONObject frpcGet() {
        JSONObject o = new JSONObject();
        try {
            File dir = frpDir();
            File view = new File(dir, "frpc.view.toml");
            File st = new File(dir, "frpc.status");
            o.put("ok", view.exists());
            o.put("live", "/data/local/tmp/veyra/frpc.toml");
            o.put("pending", new File(dir, "frpc.pending.toml").exists());
            o.put("content", view.exists() ? slurp(view) : "");
            o.put("status", parseKv(st.exists() ? slurp(st) : ""));
            if (!view.exists())
                o.put("detail", "root 侧还没导出配置：看 /data/local/tmp/veyra/frpc.log（~5 s 一次）");
        } catch (Exception e) {
            try { o.put("ok", false).put("detail", "读取失败: " + e); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject frpcPost(String body) {
        long t0 = System.currentTimeMillis();
        JSONObject r = new JSONObject();
        try {
            if (body == null || body.isEmpty()) return r.put("ok", false).put("detail", "body 需要 {content:…}");
            String content = new JSONObject(body).optString("content", "");
            content = content.replace("\r\n", "\n").replace("\r", "\n").trim();
            String err = checkFrpc(content);
            long ms = System.currentTimeMillis() - t0;
            if (err != null) return r.put("ok", false).put("ms", ms).put("detail", err);
            File dir = frpDir();
            File tmp = new File(dir, "frpc.pending.tmp");
            File out = new File(dir, "frpc.pending.toml");
            try (OutputStream os = new FileOutputStream(tmp)) {
                os.write(content.getBytes(StandardCharsets.UTF_8));
            }
            out.delete();
            if (!tmp.renameTo(out)) {
                tmp.delete();
                return r.put("ok", false).put("ms", ms).put("detail", "写入 " + out + " 失败");
            }
            return r.put("ok", true).put("ms", ms).put("ports", portsOf(content))
                    .put("detail", "已提交，root 侧 ≤10 s 内 verify 并生效（隧道会短暂断开重连）");
        } catch (Exception e) {
            try { r.put("ok", false).put("detail", "异常: " + e); } catch (Exception ignored) {}
        }
        return r;
    }

    /** Local sanity gate; root re-checks with `frpc verify` before actually applying. */
    private static String checkFrpc(String c) {
        if (c.isEmpty()) return "配置是空的";
        if (c.length() > 8192) return "配置太长（" + c.length() + " 字节，限 8192）";
        if (!c.contains("serverAddr")) return "缺少 serverAddr";
        if (!c.contains("serverPort")) return "缺少 serverPort";
        int proxies = 0;
        for (String ln : c.split("\n")) {
            String l = ln.trim();
            if (l.equals("[[proxies]]")) proxies++;
            else if (l.startsWith("localPort")) {
                int p = parseInt(l.replaceAll("[^0-9]", ""));
                if (p < 1 || p > 65535) return "localPort 无效：" + l;
            }
        }
        if (proxies == 0) return "至少要有一个 [[proxies]]";
        boolean adb = false;
        for (String ln : c.split("\n"))
            if (ln.replaceAll("[^A-Za-z0-9=]", "").equals("localPort=5555")) adb = true;
        if (!adb && !c.contains("veyra-allow-no-adb"))
            return "删掉 5555(adbd) 代理会连远程 adb 一起断掉，已拒绝；确实要删就在配置里加一行 # veyra-allow-no-adb";
        return null;
    }

    private static String slurp(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }

    private static JSONObject parseKv(String text) {
        JSONObject o = new JSONObject();
        try {
            for (String ln : text.split("\n")) {
                int i = ln.indexOf('=');
                if (i > 0) o.put(ln.substring(0, i).trim(), ln.substring(i + 1));
            }
        } catch (org.json.JSONException ignored) {}
        return o;
    }

    private static JSONArray portsOf(String c) {
        JSONArray a = new JSONArray();
        for (String ln : c.split("\n")) {
            String l = ln.trim();
            if (l.startsWith("localPort")) a.put(parseInt(l.replaceAll("[^0-9]", "")));
        }
        return a;
    }

    // ---------------- endpoint tests ----------------

    // ---------------- picker / probe helpers ----------------

    /** GET {ai_base}/models -> model ids, so the page can offer a dropdown. */
    private JSONObject fetchModels(String body) {
        long t0 = System.currentTimeMillis();
        JSONObject r = new JSONObject();
        try {
            JSONObject req = body == null || body.isEmpty() ? new JSONObject() : new JSONObject(body);
            String base = Ws.http(req.optString("base", ConfigStore.get(ctx).aiBase()));
            String key = req.optString("key", ConfigStore.get(ctx).aiKey());
            if (ConfigStore.isRedacted(key)) key = ConfigStore.get(ctx).aiKey();
            if (base.isEmpty()) return r.put("ok", false).put("detail", "AI 地址未填写");
            HttpURLConnection c = (HttpURLConnection) new URL(base + "/models").openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(8000);
            if (key != null && !key.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + key);
            int code = c.getResponseCode();
            String text = readAll(code < 400 ? c.getInputStream() : c.getErrorStream());
            long ms = System.currentTimeMillis() - t0;
            if (code != 200) {
                String hint = code == 404 ? "该网关不提供 /models，手填模型名即可"
                        : "HTTP " + code + " " + abbrev(text);
                return r.put("ok", false).put("ms", ms).put("detail", hint);
            }
            JSONArray arr = new JSONObject(text).optJSONArray("data");
            JSONArray ids = new JSONArray();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject m = arr.optJSONObject(i);
                    if (m != null && !m.optString("id").isEmpty()) ids.put(m.optString("id"));
                }
            }
            r.put("ok", true).put("ms", ms).put("models", ids);
            if (ids.length() == 0) r.put("detail", "返回里没有 data[].id");
        } catch (Exception e) {
            try { r.put("ok", false).put("ms", System.currentTimeMillis() - t0)
                    .put("detail", "异常: " + e.getMessage()); } catch (Exception ignored) {}
        }
        return r;
    }

    /** GET {tts_base}/health -> voices[] */
    private JSONObject fetchVoices(String body) {
        long t0 = System.currentTimeMillis();
        JSONObject r = new JSONObject();
        try {
            JSONObject req = body == null || body.isEmpty() ? new JSONObject() : new JSONObject(body);
            String base = Ws.http(req.optString("base", ConfigStore.get(ctx).ttsBase()));
            if (base.isEmpty()) return r.put("ok", false).put("detail", "TTS 地址未填写");
            if ("http".equals(ConfigStore.get(ctx).ttsMode())) {
                // OpenAI-compatible gateways do not list voices; these are the standard names
                org.json.JSONArray vs = new org.json.JSONArray();
                for (String v : new String[]{"alloy", "echo", "fable", "onyx", "nova", "shimmer"}) vs.put(v);
                r.put("ok", true).put("ms", System.currentTimeMillis() - t0)
                 .put("voices", vs).put("default_voice", "alloy");
            } else {
            HttpURLConnection c = (HttpURLConnection) new URL(base + "/health").openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(8000);
            int code = c.getResponseCode();
            String text = readAll(code < 400 ? c.getInputStream() : c.getErrorStream());
            long ms = System.currentTimeMillis() - t0;
            if (code != 200) return r.put("ok", false).put("ms", ms).put("detail", "HTTP " + code);
            JSONObject h = new JSONObject(text);
            r.put("ok", true).put("ms", ms)
             .put("voices", h.optJSONArray("voices"))
             .put("default_voice", h.optString("default_voice"))
             .put("sample_rate", h.optInt("sample_rate"));
            }
        } catch (Exception e) {
            try { r.put("ok", false).put("ms", System.currentTimeMillis() - t0)
                    .put("detail", "异常: " + e.getMessage()); } catch (Exception ignored) {}
        }
        return r;
    }

    /** Pen-side echo benchmark: plays from the speaker, records from the mic, measures the AEC. */
    private JSONObject echoTest(String body) {
        try {
            JSONObject req = body == null || body.isEmpty() ? new JSONObject() : new JSONObject(body);
            int seconds = Math.max(1, Math.min(6, req.optInt("seconds", 3)));
            String src = req.optString("source", ConfigStore.get(ctx).asrSource());
            boolean hw = !"0".equals(req.optString("hw", "1")) && req.optBoolean("hw", true);
            boolean sw = !"0".equals(req.optString("sw", "1")) && req.optBoolean("sw", true);
            boolean dump = "1".equals(req.optString("dump", "0"));
            JSONObject r = EchoTest.run(ctx, seconds, EchoTest.source(src), sw ? new EchoCanceler() : null, hw, dump);
            r.put("source_used", src);
            r.put("hw_effects", hw).put("sw_aec", sw);
            return r;
        } catch (Exception e) {
            JSONObject r = new JSONObject();
            try { r.put("ok", false).put("detail", "异常: " + e.getMessage()); } catch (Exception ignored) {}
            return r;
        }
    }

    /**
     * Web "AI 试问": one throwaway round through the live client (MCP tools included,
     * nothing written to the conversation history, no TTS). Reports the text, the latency
     * and which tools actually ran -- without it there is no way to tell whether MCP is
     * being called except by shouting at the pen.
     */
    /** drop the stored conversation: bad ASR fragments and old "我没有工具" answers
     *  keep steering later rounds, and the pen has no other way to forget them. */
    private JSONObject clearHistory() {
        JSONObject r = new JSONObject();
        try {
            AiClient client = ai;
            if (client == null) return r.put("ok", false).put("detail", "AI 客户端未就绪");
            int n = AiClient.staticHistory().size();
            // only the pen's own copy (chat log + AI context): no MCP call on this path,
            // so the model's long-term memory on the MCP server is never touched here
            client.clearHistory();
            r.put("ok", true).put("cleared", n)
                    .put("detail", n + " 条已清空（笔上记录 + AI 上下文；MCP 记忆未动）");
        } catch (Exception e) {
            try { r.put("ok", false).put("detail", "异常: " + e.getMessage()); } catch (Exception ignored) {}
        }
        return r;
    }

    /**
     * Call mode from the page (POST {on:"1"|"0"|"toggle"}). The pen is usually nowhere in
     * reach when someone wants to hang up, and adb key injection cannot produce a real
     * long press on this firmware, so the switch has to be in the protocol.
     */
    private JSONObject callDebug(String body) {
        JSONObject r = new JSONObject();
        try {
            boolean cur = asr != null && asr.isCallMode();
            String want0 = new JSONObject(body).optString("on", "toggle").trim().toLowerCase(java.util.Locale.US);
            if (want0.equals("interrupt")) {
                UiHub.cmdCallInterrupt();
                return r.put("ok", true).put("call", cur).put("detail", "已让笔闭嘴（正在生成的这轮也丢掉）");
            }
            boolean want;
            if (want0.equals("1") || want0.equals("true") || want0.equals("on") || want0.equals("call")) want = true;
            else if (want0.equals("0") || want0.equals("false") || want0.equals("off") || want0.equals("hangup")) want = false;
            else want = !cur;
            if (want != cur) UiHub.cmdCallToggle();
            long until = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < until && ((asr == null) || asr.isCallMode() != want)) {
                Thread.sleep(50);
            }
            boolean now = asr != null && asr.isCallMode();
            r.put("ok", true).put("call", now);
            if (now && !ConfigStore.get(ctx).callMode())
                r.put("detail", "通话模式已打开（设置里 call_mode=0，按键进不去）");
            else r.put("detail", now ? "通话中：直接说话，静音即发送" : "已挂断");
        } catch (Exception e) {
            try { r.put("ok", false).put("detail", "异常: " + e.getMessage()); } catch (Exception ignored) {}
        }
        return r;
    }

    // ---------- text chat for the web page ----------

    /**
     * {text} -> full pipeline (history + pen UI + optional TTS), answer back to the
     * browser. The endpoint may take a while: DeepSeek-style gateways have no
     * streaming, so the caller simply waits for the finished round.
     */
    private JSONObject chatWeb(String body) {
        JSONObject r = new JSONObject();
        try {
            String q = new JSONObject(body).optString("text").trim();
            if (q.isEmpty()) return r.put("ok", false).put("detail", "内容为空");
            CoreService c = core;
            if (c == null) return r.put("ok", false).put("detail", "服务未就绪");
            String a = c.chatSync(q, 170000);
            if (a.startsWith("ERR:")) return r.put("ok", false).put("detail", a.substring(4));
            return r.put("ok", true).put("answer", a);
        } catch (Exception e) {
            try { r.put("ok", false).put("detail", String.valueOf(e.getMessage())); }
            catch (org.json.JSONException ignored) {}
            return r;
        }
    }

    private JSONObject askDebug(String body) {
        JSONObject r = new JSONObject();
        long t0 = System.currentTimeMillis();
        AiClient client = ai;
        try {
            String q = new JSONObject(body).optString("text").trim();
            if (q.isEmpty()) return r.put("ok", false).put("detail", "问题为空");
            if (client == null) return r.put("ok", false).put("detail", "AI 客户端未就绪");
            final StringBuilder text = new StringBuilder();
            final String[] err = {null};
            final boolean[] done = {false};
            final Object lock = new Object();
            client.ask(q, new AiClient.Callback() {
                @Override public void onToken(String delta) {
                    synchronized (lock) { text.append(delta); }
                }
                @Override public void onDone(String full) {
                    synchronized (lock) { text.setLength(0); text.append(full); done[0] = true; lock.notifyAll(); }
                }
                @Override public void onError(String message) {
                    synchronized (lock) { err[0] = message; done[0] = true; lock.notifyAll(); }
                }
            }, false, false);
            synchronized (lock) {
                long stop = System.currentTimeMillis() + 120000;
                while (!done[0] && System.currentTimeMillis() < stop) {
                    long left = stop - System.currentTimeMillis();
                    if (left > 0) lock.wait(left);
                }
            }
            JSONArray used = new JSONArray(client.lastToolCalls());
            r.put("ok", err[0] == null).put("ms", System.currentTimeMillis() - t0)
             .put("text", text.toString()).put("tools", used).put("partial", !done[0]);
            if (err[0] != null) r.put("detail", err[0]);
            else if (!done[0]) r.put("detail", "120 s 未完成，已返回收到的部分");
            else if (used.length() == 0) r.put("detail", "模型没有调用任何工具");
            else r.put("detail", used.length() + " 次工具调用");
            return r;
        } catch (Exception e) {
            try {
                r.put("ok", false).put("ms", System.currentTimeMillis() - t0)
                 .put("detail", "异常: " + e.getMessage());
            } catch (org.json.JSONException ignored) {}
            return r;
        }
    }

    /**
     * The web page's per-tool switch needs the full directory: for every configured
     * server fetch tools/list and return {name, description, disabled}. Descriptions
     * are capped so a 67-tool mcphub does not drag megabytes through the pen's Wi-Fi.
     */
    private JSONObject mcpTools(String body) {
        long t0 = System.currentTimeMillis();
        JSONObject r = new JSONObject();
        try {
            ConfigStore cfg = ConfigStore.get(ctx);
            JSONArray servers = McpClient.servers(cfg);
            if (servers.length() == 0) return r.put("ok", false).put("detail", "还没配置 MCP 服务");
            McpClient client = new McpClient(ctx);
            JSONArray out = new JSONArray();
            for (int i = 0; i < servers.length(); i++) {
                JSONObject s = servers.optJSONObject(i);
                if (s == null) continue;
                JSONObject e = new JSONObject();
                e.put("name", s.optString("name", "mcp" + i));
                e.put("url", s.optString("url", ""));
                e.put("enabled", s.optBoolean("enabled", true));
                JSONArray dis = s.optJSONArray("disabled");
                JSONArray toolsArr = new JSONArray();
                try {
                    JSONArray tools = client.listTools(s.optString("url", ""),
                            s.optString("headers", ""), s.optString("token", ""));
                    for (int t = 0; t < tools.length(); t++) {
                        JSONObject to = tools.optJSONObject(t);
                        if (to == null) continue;
                        String nm = to.optString("name");
                        if (nm.isEmpty()) continue;
                        String d = to.optString("description", "").replace('\n', ' ');
                        if (d.length() > 500) d = d.substring(0, 500) + "…";
                        toolsArr.put(new JSONObject().put("name", nm).put("description", d)
                                .put("disabled", McpClient.isDisabled(dis, nm)));
                    }
                } catch (Exception ex) {
                    e.put("error", String.valueOf(ex.getMessage()));
                }
                e.put("count", toolsArr.length());
                e.put("tools", toolsArr);
                out.put(e);
            }
            r.put("ok", true).put("ms", System.currentTimeMillis() - t0).put("servers", out);
        } catch (Exception e) {
            try { r.put("ok", false).put("detail", "异常: " + e.getMessage()); }
            catch (org.json.JSONException ignored) {}
        }
        return r;
    }

    private JSONObject runTest(String which) {
        long t0 = System.currentTimeMillis();
        JSONObject r = new JSONObject();
        ConfigStore cfg = ConfigStore.get(ctx);
        try {
            switch (which) {
                case "asr": {
                    ConfigStore acfg = ConfigStore.get(ctx);
                    if ("http".equals(acfg.asrMode())) {
                        if (acfg.asrBase().isEmpty()) return r.put("ok", false).put("detail", "ASR 地址未填写");
                        String url = Ws.http(acfg.asrBase()).replaceAll("/+$", "") + "/audio/transcriptions";
                        byte[] wav = AsrLink.wavWrap(new byte[9600]);      // 0.3 s of silence
                        okhttp3.MultipartBody mb = new okhttp3.MultipartBody.Builder()
                                .setType(okhttp3.MultipartBody.FORM)
                                .addFormDataPart("file", "test.wav",
                                        okhttp3.RequestBody.create(okhttp3.MediaType.parse("audio/wav"), wav))
                                .addFormDataPart("model", acfg.asrModel())
                                .build();
                        Request.Builder rb = new Request.Builder().url(url).post(mb);
                        String key = acfg.aiKey();
                        if (!key.isEmpty()) rb.header("Authorization", "Bearer " + key);
                        try (okhttp3.Response resp = HTTP.newCall(rb.build()).execute()) {
                            long ms = System.currentTimeMillis() - t0;
                            String txt = resp.body() != null ? resp.body().string() : "";
                            if (resp.code() == 200)
                                r.put("ok", true).put("ms", ms)
                                 .put("detail", "转写端点可用（模型 " + acfg.asrModel() + "）");
                            else r.put("ok", false).put("ms", ms)
                                 .put("detail", "HTTP " + resp.code() + " " + abbrev(txt));
                        }
                        break;
                    }
                    String url = Ws.ws(cfg.asrBase());
                    if (url.isEmpty()) return r.put("ok", false).put("detail", "ASR 地址未填写");
                    url = url + "/ws/asr";
                    boolean[] opened = {false};
                    final String[] fail = {""};
                    final Object lock = new Object();
                    WebSocket ws = HTTP.newWebSocket(new Request.Builder().url(url).build(),
                            new WebSocketListener() {
                                @Override public void onOpen(WebSocket w, okhttp3.Response resp) {
                                    opened[0] = true;
                                    synchronized (lock) { lock.notifyAll(); }
                                }
                                @Override public void onFailure(WebSocket w, Throwable t, okhttp3.Response resp) {
                                    fail[0] = (t == null ? "?" : t.getClass().getSimpleName() + ": " + t.getMessage())
                                            + (resp == null ? "" : " http=" + resp.code());
                                    synchronized (lock) { lock.notifyAll(); }
                                }
                            });
                    synchronized (lock) { lock.wait(8000); }
                    long ms = System.currentTimeMillis() - t0;
                    if (opened[0]) r.put("ok", true).put("ms", ms).put("detail", "WS 连接成功");
                    else if (!fail[0].isEmpty()) r.put("ok", false).put("ms", ms)
                            .put("error", fail[0]).put("detail", "WS 握手失败：" + fail[0]);
                    else r.put("ok", false).put("ms", ms).put("detail", "WS 连接超时（8s 无响应）");
                    ws.cancel();
                    break;
                }
                case "tts": {
                    ConfigStore tcfg = ConfigStore.get(ctx);
                    if ("http".equals(tcfg.ttsMode())) {
                        if (tcfg.ttsBase().isEmpty()) return r.put("ok", false).put("detail", "TTS 地址未填写");
                        String url = Ws.http(tcfg.ttsBase()).replaceAll("/+$", "") + "/audio/speech";
                        JSONObject req = new JSONObject();
                        req.put("model", tcfg.ttsModel());
                        req.put("input", "嗯");
                        req.put("voice", tcfg.ttsVoice());
                        req.put("response_format", "pcm");
                        Request.Builder rb = new Request.Builder().url(url)
                                .post(okhttp3.RequestBody.create(
                                        okhttp3.MediaType.parse("application/json"), req.toString()));
                        String key = tcfg.aiKey();
                        if (!key.isEmpty()) rb.header("Authorization", "Bearer " + key);
                        try (okhttp3.Response resp = HTTP.newCall(rb.build()).execute()) {
                            long ms = System.currentTimeMillis() - t0;
                            int bytes = resp.body() != null ? resp.body().bytes().length : 0;
                            if (resp.code() == 200 && bytes > 0)
                                r.put("ok", true).put("ms", ms)
                                 .put("detail", "合成 " + bytes + " B PCM（模型 " + tcfg.ttsModel() + "）");
                            else r.put("ok", false).put("ms", ms)
                                 .put("detail", "HTTP " + resp.code() + (bytes > 0 ? " · " + bytes + " B" : ""));
                        }
                        break;
                    }
                    String url = Ws.http(cfg.ttsBase());
                    if (url.isEmpty()) return r.put("ok", false).put("detail", "TTS 地址未填写");
                    HttpURLConnection c = (HttpURLConnection) new URL(url + "/health").openConnection();
                    c.setConnectTimeout(5000);
                    c.setReadTimeout(5000);
                    int code = c.getResponseCode();
                    long ms = System.currentTimeMillis() - t0;
                    if (code == 200) {
                        JSONObject h = new JSONObject(readAll(c.getInputStream()));
                        r.put("ok", true).put("ms", ms).put("detail", "ok")
                         .put("voices", h.optJSONArray("voices"))
                         .put("asr_sample_rate", h.optInt("asr_sample_rate"));
                    } else {
                        r.put("ok", false).put("ms", ms).put("detail", "HTTP " + code);
                    }
                    break;
                }
                case "ai": {
                    String url = Ws.http(cfg.aiBase());
                    if (url.isEmpty()) return r.put("ok", false).put("detail", "AI 地址未填写");
                    String m = cfg.aiModel();
                    if (m.isEmpty()) m = "gpt-4o-mini";
                    JSONObject body = new JSONObject();
                    body.put("model", m);
                    body.put("stream", false);
                    body.put("max_tokens", 1);
                    org.json.JSONArray msgs = new org.json.JSONArray();
                    msgs.put(new JSONObject().put("role", "user").put("content", "ping"));
                    body.put("messages", msgs);
                    Request.Builder rb = new Request.Builder()
                            .url(url + "/chat/completions")
                            .post(RequestBody.create(
                                    okhttp3.MediaType.parse("application/json"), body.toString()));
                    String key = cfg.aiKey();
                    if (key != null && !key.isEmpty())
                        rb.header("Authorization", "Bearer " + key);
                    try (okhttp3.Response resp = HTTP.newCall(rb.build()).execute()) {
                        long ms = System.currentTimeMillis() - t0;
                        String text = resp.body().string();
                        String why = resp.code() == 200 ? null
                                : "HTTP " + resp.code() + " " + abbrev(text);
                        if (why == null)
                            why = AiClient.nonStreamProblem(text, resp.header("Content-Type", ""));
                        // some gateways answer max_tokens=1 with reasoning_content and
                        // content:null - that is a live endpoint, not a wrong ai_base
                        boolean empty = AiClient.extractMessage(text) == null;
                        if (why == null && empty && !AiClient.hasChoice(text))
                            why = "响应不含 choices（检查 ai_base 路径与 ai_model）";
                        r.put("ok", why == null).put("ms", ms)
                         .put("detail", why != null ? why
                                 : (empty ? "chat ok（正文为空，模型只回了思考字段）" : "chat ok"));
                    }
                    break;
                }
                case "gateway": {
                    String url = Ws.ws(cfg.gatewayBase());
                    if (url.isEmpty()) return r.put("ok", false).put("detail", "Hub 地址未填写");
                    // HttpUrl.parse() refuses ws://, so ask with the http equivalent
                    okhttp3.HttpUrl hu = okhttp3.HttpUrl.parse(Ws.http(cfg.gatewayBase()));
                    String dnsInfo = hu == null ? "" : VeyraDns.describe(hu.host());
                    final JSONObject[] got = {new JSONObject()};
                    final String[] fail = {""};
                    final Object lock = new Object();
                    // a public hub asks for pen_token (ConfigStore: gateway_token)
                    String hello = "{\"type\":\"hello\"}";
                    try {
                        JSONObject h = new JSONObject();
                        h.put("type", "hello");
                        if (!cfg.gatewayToken().isEmpty()) h.put("token", cfg.gatewayToken());
                        if (!cfg.gatewayAgent().isEmpty()) h.put("agent", cfg.gatewayAgent());
                        hello = h.toString();
                    } catch (org.json.JSONException ignored) {}
                    final String helloMsg = hello;
                    WebSocket ws = HTTP.newWebSocket(new Request.Builder().url(url).build(),
                            new WebSocketListener() {
                                @Override public void onOpen(WebSocket w, okhttp3.Response resp) {
                                    w.send(helloMsg);
                                }
                                @Override public void onMessage(WebSocket w, String text) {
                                    try { got[0] = new JSONObject(text); } catch (Exception ignored) {}
                                    synchronized (lock) { lock.notifyAll(); }
                                }
                                @Override public void onFailure(WebSocket w, Throwable t, okhttp3.Response resp) {
                                    fail[0] = (t == null ? "?" : t.getClass().getSimpleName() + ": " + t.getMessage())
                                            + (resp == null ? "" : " http=" + resp.code());
                                    synchronized (lock) { lock.notifyAll(); }
                                }
                            });
                    synchronized (lock) { lock.wait(8000); }
                    long ms = System.currentTimeMillis() - t0;
                    r.put("dns", dnsInfo);
                    if (dnsInfo.startsWith("198.18.") || dnsInfo.startsWith("198.19."))
                        r.put("hint", "DNS 被本地代理劫持（fake-ip 198.18.x.x）：在「DNS 覆盖」里把域名钉到真实 IP");
                    if (got[0].has("codex") || got[0].has("mode")) {
                        org.json.JSONArray ag = got[0].optJSONArray("agents");
                        StringBuilder names = new StringBuilder();
                        int online = 0;
                        if (ag != null) {
                            for (int i = 0; i < ag.length(); i++) {
                                JSONObject x = ag.optJSONObject(i);
                                if (x == null) continue;
                                if (x.optBoolean("online")) online++;
                                if (names.length() > 0) names.append('/');
                                names.append(x.optString("name")).append(x.optBoolean("online") ? "" : "(离线)");
                            }
                        }
                        r.put("ok", true).put("ms", ms)
                         .put("codex", got[0].optString("codex"))
                         .put("mode", got[0].optString("mode"))
                         .put("agents", ag == null ? new org.json.JSONArray() : ag)
                         .put("agent", got[0].optString("agent"))
                         .put("detail", ag == null ? "hello_ok（旧版单进程 gateway）"
                                 : "hub ok · " + online + " 台 agent 在线：" + names);
                    } else if (!fail[0].isEmpty()) {
                        r.put("ok", false).put("ms", ms).put("error", fail[0]).put("dns", dnsInfo)
                         .put("detail", "握手失败：" + fail[0]);
                    } else {
                        r.put("ok", false).put("ms", ms)
                         .put("detail", "连上了但 hello_ok 里没有 codex/mode（hub 版本过旧？）");
                    }
                    ws.cancel();
                    break;
                }
                case "mcp": {
                    JSONArray servers = McpClient.servers(cfg);
                    if (!cfg.mcpEnabled()) return r.put("ok", false).put("detail", "MCP 未启用（Web 页勾选）");
                    if (servers.length() == 0) return r.put("ok", false).put("detail", "还没配置 MCP 服务");
                    McpClient client = new McpClient(ctx);
                    JSONArray per = new JSONArray();
                    int total = 0;
                    boolean any = false;
                    for (int i = 0; i < servers.length(); i++) {
                        JSONObject one = client.probe(servers.optJSONObject(i));
                        per.put(one);
                        total += one.optInt("tools");
                        any |= one.optBoolean("ok");
                    }
                    r.put("ok", any).put("ms", System.currentTimeMillis() - t0)
                     .put("servers", per).put("tools", total)
                     .put("detail", any ? (total + " 个工具") : "全部 MCP 服务都连不上");
                    break;
                }
                default:
                    return r.put("ok", false).put("detail", "unknown test: " + which);
            }
        } catch (Exception e) {
            try {
                r.put("ok", false).put("ms", System.currentTimeMillis() - t0)
                 .put("detail", "异常: " + e.getMessage());
            } catch (org.json.JSONException ignored) {}
        }
        return r;
    }
}
