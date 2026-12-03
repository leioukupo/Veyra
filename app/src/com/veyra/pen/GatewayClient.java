package com.veyra.pen;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * Persistent WS client to the codex HUB ({gatewayBase}).
 * The hub fronts a fleet of codex agents (beszel-style: every agent dials the
 * hub, so the pen only ever needs one address), hence the agent routing fields:
 *   pen -> hub : hello{token,agent} | select{agent} | run{text} | approve{id}
 *               | deny{id} | stop | reset
 *   hub -> pen : hello_ok{codex,mode,agent,agents,pending} | agents{agents,pending}
 *               | state{s,agent} | chunk{kind,text,agent}
 *               | approval{id,prompt,agent} | final{text,agent} | error{...}
 * gateway_token is only needed when the hub sets pen_token.
 */
public class GatewayClient {

    public interface Callback {
        void onState(String s);               // idle|connecting|up|down
        void onHello(String codex, String mode);
        void onGwState(String s);             // idle|thinking|running|approval|done|error
        void onChunk(String kind, String text);   // thought|message|tool
        void onApproval(String id, String prompt);
        void onFinal(String text);
        void onError(String message);
        /** the hub's codex fleet: [{name,online,busy,codex,workdir},...], the machine
         *  it routes us to, and machines waiting for approval */
                        void onAgents(org.json.JSONArray agents, String routed,
                                      org.json.JSONArray pending);
        /** codex conversations already recorded on the machine this pen drives.
         *  ghosts/pruned count codex index rows whose journal was already gone --
         *  the untitled chats the machine's own Codex panel could not open. */
                        void onSessions(org.json.JSONArray sessions,
                                        int ghosts, int pruned);
        /** one of those conversations, opened: {id,title,cwd,messages:[{role,text,ts}]} */
                        void onSession(org.json.JSONObject session);
        /** the machine's answer to archive / delete: {op,key,ok,error,path} */
                        void onSessionOp(org.json.JSONObject result);
    }

    private final Context ctx;
    private final Callback cb;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService io =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "gw");
                t.setDaemon(true);
                return t;
            });

    // pingInterval matters: after a hub restart the old socket is half-open, and
    // without protocol-level pings the pen would sit on it for minutes -- showing a
    // stale fleet and a green light while nothing works (readTimeout cannot help a
    // WS, so the socket must be proven alive instead).
    private final OkHttpClient http = new OkHttpClient.Builder().dns(VeyraDns.get())
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(15, TimeUnit.SECONDS)   // okhttp 3.12 has no pingTimeout
            .build();

    private volatile WebSocket ws;
    private volatile boolean wsOpen;
    private volatile long lastRxMs;
    /** how long the hub may stay quiet before the socket is considered dead */
    private static final long SILENCE_MS = 45000L;
    /** the endpoint the current socket (or the pending handshake) belongs to */
    private volatile String connectedBase = "";
    private volatile String pendingRun;   // run() that the gateway has not answered yet
    private volatile int runAttempts;
    private volatile String state = "idle";
    private volatile long backoffMs = 1000;
    /** the fleet the hub last reported, and the agent it routes us to */
    private volatile JSONArray agents = new JSONArray();
    /** machines that dialed with the right agent_token but are not approved yet */
    private volatile JSONArray pending = new JSONArray();
    private volatile String agentName = "";

    public GatewayClient(Context ctx, Callback cb) {
        this.ctx = ctx;
        this.cb = cb;
    }

    public void refresh() {
        io.execute(() -> {
            String base = ConfigStore.get(ctx).gatewayBase();
            if (base.isEmpty()) {
                close();
                connectedBase = "";
                setState("idle");
                return;
            }
            if (wsOpen && base.equals(connectedBase)) return;
            if (wsOpen) {
                // gateway address changed in the web page -> re-handshake against the new one
                Log.i("VeyraGw", "gateway endpoint changed " + connectedBase + " -> " + base);
                close();
                backoffMs = 1000;
            }
            setState("connecting");
            connect(base);
        });
    }

    /**
     * Second line of defence: the hub pushes a heartbeat every heartbeat_s(10 s), so
     * silence for longer than that means the peer is gone even if okhttp has not
     * noticed a missed pong yet.
     */
    private void scheduleWatchdog() {
        io.schedule(() -> {
            if (!wsOpen) return;
            long quiet = System.currentTimeMillis() - lastRxMs;
            if (quiet > SILENCE_MS) {
                Log.w("VeyraGw", "hub silent for " + quiet / 1000 + "s -- dropping socket");
                Metrics.get().setGwReason("hub 无响应 " + (quiet / 1000) + "s");
                close();
                backoffMs = 1000;
                refresh();
                return;
            }
            scheduleWatchdog();
        }, SILENCE_MS / 3, TimeUnit.MILLISECONDS);
    }

    private void connect(String base) {
        connectedBase = base;
        String url = Ws.ws(base);
        setState("connecting");
        try {
            ws = http.newWebSocket(new Request.Builder().url(url).build(), new Listener());
            scheduleWatchdog();
        } catch (Exception e) {
            Log.w("GatewayClient", "connect", e);
            scheduleRetry();
        }
    }

    private void scheduleRetry() {
        if (ConfigStore.get(ctx).gatewayBase().isEmpty()) return;
        setState("down");
        io.schedule(this::refresh, backoffMs, TimeUnit.MILLISECONDS);
        backoffMs = Math.min(backoffMs * 2, 30000);
    }

    private void close() {
        WebSocket w = ws;
        if (w != null) {
            try { w.cancel(); } catch (Exception ignored) {}
        }
        wsOpen = false;
    }

    private void setState(String s) {
        if (state.equals(s)) return;
        state = s;
        Metrics.get().setGwState(s.equals("up") ? "up" : (s.equals("down") ? "down" : "idle"));
        main.post(() -> cb.onState(s));
    }

    private void sendText(String s) {
        WebSocket w = ws;
        if (w == null || !wsOpen) {
            Log.w("VeyraGw", "send skipped (open=" + wsOpen + "): " + s);
            return;
        }
        boolean ok;
        try { ok = w.send(s); } catch (Exception e) { Log.w("VeyraGw", "send", e); return; }
        Log.d("VeyraGw", "sent ok=" + ok + " bytes=" + s.length());
    }

    // ---------- protocol ----------

    private void sendJson(String type, String extra) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", type);
            if (extra != null) o.put("text", extra);
            sendText(o.toString());
        } catch (Exception ignored) {}
    }

    private void sendId(String type, String id) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", type);
            o.put("id", id);
            sendText(o.toString());
        } catch (Exception ignored) {}
    }

    public void run(String text) {
        if (text == null || text.trim().isEmpty()) return;
        pendingRun = text;
        runAttempts = 0;
        sendRun();
    }

    /** Sends (or re-sends) the pending instruction and starts the delivery watchdog. */
    private void sendRun() {
        String t = pendingRun;
        if (t == null) return;
        runAttempts++;
        sendJson("run", t);
        io.schedule(this::checkRunDelivery, 4000, TimeUnit.MILLISECONDS);
    }

    /**
     * okhttp happily accepts a write into a socket whose peer is already gone, so a
     * run can vanish without any error (typical right after the gateway restarted).
     * If the gateway stayed silent, reconnect and re-send the instruction.
     */
    private void checkRunDelivery() {
        if (pendingRun == null) return;                       // gateway answered
        if (wsOpen && System.currentTimeMillis() - lastRxMs < 3500) return;  // alive, just slow
        if (runAttempts >= 3) {
            pendingRun = null;
            Log.w("VeyraGw", "run undeliverable after " + runAttempts + " attempts");
            main.post(() -> cb.onError("Gateway 无响应（已重试）"));
            return;
        }
        Log.w("VeyraGw", "run unacknowledged, reconnecting (attempt " + (runAttempts + 1) + ")");
        close();
        refresh();
    }

    /** A hub on the public internet may require pen_token; the preferred agent
     *  is sent too so a reconnect lands on the same codex machine. */
    private void sendHello() {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "hello");
            String tok = ConfigStore.get(ctx).gatewayToken();
            if (!tok.isEmpty()) o.put("token", tok);
            String ag = ConfigStore.get(ctx).gatewayAgent();
            if (!ag.isEmpty()) o.put("agent", ag);
            sendText(o.toString());
        } catch (Exception ignored) {}
    }

    /**
     * Ask the routed machine for the codex conversations it already has (its own
     * rollout journals). Answers come back as sessions / session events.
     */
    public void requestSessions(int limit) {
        io.execute(() -> {
            try {
                JSONObject o = new JSONObject();
                o.put("type", "sessions");
                o.put("limit", limit > 0 ? limit : 30);
                sendText(o.toString());
            } catch (Exception ignored) {}
        });
    }

    public void requestSession(String key) { requestSession(key, 0); }

    /**
     * One window of a conversation: `skip` items are already on screen, so the page
     * can keep pulling the rest as the user scrolls to the bottom instead of showing
     * the first N and going quiet.
     */
    public void requestSession(String key, int skip) {
        if (key == null || key.isEmpty()) return;
        io.execute(() -> {
            try {
                JSONObject o = new JSONObject();
                o.put("type", "session");
                o.put("id", key);
                if (skip != 0) o.put("skip", skip);   // -1 = the LAST window
                sendText(o.toString());
            } catch (Exception ignored) {}
        });
    }

    /**
     * Archive / delete one of that machine's codex conversations. The agent does it
     * on its own files (archive moves the rollout into archived_sessions, delete
     * removes it), so the pen only asks -- and refuses to guess at paths.
     */
    public void requestSessionOp(String action, String key) {
        if (key == null || key.isEmpty()) return;
        io.execute(() -> {
            try {
                JSONObject o = new JSONObject();
                o.put("type", "archive".equals(action) ? "session_archive" : "session_del");
                o.put("key", key);
                sendText(o.toString());
            } catch (Exception ignored) {}
        });
    }

    /** Drive a specific codex machine of the hub's fleet (persisted). */
    public void selectAgent(String name) {
        ConfigStore.get(ctx).set("gateway_agent", name == null ? "" : name);
        // the hub confirms with state{agent}; until then the UI (and the transcript
        // tag) should already say the machine the user just picked
        if (name != null && !name.isEmpty()) {
            agentName = name;
            Metrics.get().setGwFleet(name, agents.length(), onlineCount(agents));
        }
        io.execute(() -> {
            try {
                JSONObject o = new JSONObject();
                o.put("type", "select");
                o.put("agent", name == null ? "" : name);
                sendText(o.toString());
            } catch (Exception ignored) {}
        });
    }

    public String agentName() { return agentName; }

    public JSONArray fleet() { return agents; }

    /**
     * Re-pull the fleet over the hub's HTTP API and replace the pushed copy. An
     * approve/unpin/forget from the web page ends here, otherwise the very next
     * render shows the list as it was before the click.
     */
    public void refreshFleet() {
        try {
            JSONObject o = new JSONObject(hubApi("/api/agents"));
            JSONArray a = o.optJSONArray("agents");
            JSONArray pd = o.optJSONArray("pending");
            if (a != null) agents = a;
            if (pd != null) pending = pd;
            Metrics.get().setGwFleet(agentName, agents.length(), onlineCount(agents));
        } catch (Exception e) {
            Log.w("VeyraGw", "refreshFleet", e);
        }
    }

    public JSONArray pendingFleet() { return pending; }

    /** one short line per hub frame: the frame is the signal, the payload is not */
    private static String briefFrame(String text) {
        if (text == null) return "null";
        String head = text.length() > 90 ? text.substring(0, 90) + "…" : text;
        return "len=" + text.length() + " " + head.replace('\n', ' ');
    }

    private static int onlineCount(JSONArray a) {
        int n = 0;
        for (int i = 0; i < a.length(); i++) {
            JSONObject x = a.optJSONObject(i);
            if (x != null && x.optBoolean("online")) n++;
        }
        return n;
    }

    /**
     * One-shot GET against the hub's own HTTP API (/api/agents, /api/pin ...).
     * Approving a machine is an operator action and answers with a body, which the
     * WS protocol deliberately does not do. gateway_base may be https (behind a
     * reverse proxy) or ws/wss -- Ws.http normalises both; the pen token rides as
     * ?token= because that is what the hub accepts from a browser too.
     */
    public String hubApi(String pathAndQuery) {
        String base = Ws.http(ConfigStore.get(ctx).gatewayBase());
        if (base.isEmpty()) return "{\"ok\":false,\"error\":\"gateway_base 未填写\"}";
        String url = base + pathAndQuery;
        String tok = ConfigStore.get(ctx).gatewayToken();
        try {
            if (!tok.isEmpty())
                url += (url.indexOf('?') >= 0 ? "&" : "?") + "token="
                        + java.net.URLEncoder.encode(tok, "utf-8");
        } catch (Exception ignored) {}
        try (Response r = http.newBuilder().readTimeout(8, TimeUnit.SECONDS).build()
                .newCall(new Request.Builder().url(url).get().build()).execute()) {
            String b = r.body() == null ? "" : r.body().string();
            // the fleet payload is ~1.5 KB and arrives on a timer: logging it whole used to
            // flush every other line out of the pen's 256 KB logcat ring buffer
            Log.i("VeyraGw", "hubApi " + pathAndQuery + " -> HTTP " + r.code()
                    + " len=" + b.length() + " " + (b.length() > 80 ? b.substring(0, 80) + "…" : b));
            return b.isEmpty() ? "{\"ok\":false,\"error\":\"HTTP " + r.code() + "\"}" : b;
        } catch (Exception e) {
            Log.w("VeyraGw", "hubApi " + pathAndQuery, e);
            return "{\"ok\":false,\"error\":\"" + e + "\"}";
        }
    }

    public void approve(String id) { sendId("approve", id); }

    public void deny(String id) { sendId("deny", id); }

    public void stop() { sendJson("stop", null); }

    public void reset() { sendJson("reset", null); }

    public boolean isUp() { return wsOpen; }

    private class Listener extends WebSocketListener {
        @Override
        public void onOpen(WebSocket w, Response resp) {
            wsOpen = true;
            lastRxMs = System.currentTimeMillis();
            backoffMs = 1000;
            setState("up");
            Metrics.get().setGwReason("");
            Log.d("VeyraGw", "onOpen, sending hello");
            sendHello();
            if (pendingRun != null) {
                Log.w("VeyraGw", "re-sending pending run on reconnect");
                sendRun();
            }
        }

        @Override
        public void onMessage(WebSocket w, String text) {
            Log.d("VeyraGw", "onMessage: " + briefFrame(text));
            try {
                JSONObject o = new JSONObject(text);
                String type = o.optString("type");
                if (!type.equals("hello_ok")) {
                    lastRxMs = System.currentTimeMillis();
                    pendingRun = null;          // the gateway is working on it
                }
                if (type.equals("hello_ok") || type.equals("agents")) {
                    JSONArray a = o.optJSONArray("agents");
                    JSONArray pd = o.optJSONArray("pending");
                    if (pd != null) pending = pd;
                    if (a != null) {
                        agents = a;
                        String routed = o.optString("agent", "");
                        // hello_ok/agents name the machine this pen drives; an empty
                        // value means "hub picks", so resolve it from the fleet view
                        if (routed.isEmpty()) routed = routedName(a);
                        if (!routed.isEmpty()) agentName = routed;
                        int online = onlineCount(a);
                        Metrics.get().setGwFleet(agentName, a.length(), online);
                        final JSONArray fa = a;
                        final String fr = agentName;
                        final JSONArray fp = pending;
                        main.post(() -> cb.onAgents(fa, fr, fp));
                    }
                }
                if (type.equals("hello_ok")) {
                    main.post(() -> cb.onHello(o.optString("codex"), o.optString("mode")));
                } else if (type.equals("state")) {
                    final String s = o.optString("s", o.optString("state"));
                    String who = o.optString("agent", "");
                    if (!who.isEmpty() && !who.equals(agentName)) {
                        agentName = who;
                        Metrics.get().setGwFleet(who, agents.length(),
                                onlineCount(agents));
                    }
                    main.post(() -> cb.onGwState(s));
                } else if (type.equals("chunk")) {
                    final String kind = o.optString("kind");
                    final String t = o.optString("text");
                    main.post(() -> cb.onChunk(kind, t));
                } else if (type.equals("approval")) {
                    final String id = o.optString("id");
                    final String prompt = o.optString("prompt");
                    main.post(() -> cb.onApproval(id, prompt));
                } else if (type.equals("final")) {
                    final String t = o.optString("text");
                    main.post(() -> cb.onFinal(t));
                } else if (type.equals("sessions")) {
                    final JSONArray list = o.optJSONArray("sessions");
                    final int ghosts = o.optInt("ghosts"), pruned = o.optInt("pruned");
                    Metrics.get().setCodexSessions(list == null ? 0 : list.length());
                    main.post(() -> cb.onSessions(list == null ? new JSONArray() : list,
                            ghosts, pruned));
                } else if (type.equals("session")) {
                    final JSONObject ses = o.optJSONObject("session");
                    main.post(() -> cb.onSession(ses == null ? new JSONObject() : ses));
                } else if (type.equals("session_op")) {
                    final JSONObject r2 = o;
                    main.post(() -> cb.onSessionOp(r2));
                } else if (type.equals("error")) {
                    final String m = o.optString("message");
                    main.post(() -> cb.onError(m));
                }
            } catch (Exception e) {
                Log.w("GatewayClient", "msg", e);
            }
        }

        @Override
        public void onFailure(WebSocket w, Throwable t, Response resp) {
            wsOpen = false;
            String why = (t == null ? "?" : t.getClass().getSimpleName() + ": " + t.getMessage())
                    + (resp == null ? "" : " http=" + resp.code());
            Log.w("VeyraGw", "hub link failed: " + why);
            Metrics.get().setGwReason(why);
            scheduleRetry();
        }

        @Override
        public void onClosed(WebSocket w, int code, String reason) {
            wsOpen = false;
            Log.w("VeyraGw", "hub closed the link: code=" + code + " reason=" + reason);
            Metrics.get().setGwReason("hub closed (" + reason + ")");
            scheduleRetry();
        }
    }

    /** the agent the hub flags as serving us (busy/idle online pick otherwise) */
    private static String routedName(JSONArray a) {
        for (int i = 0; i < a.length(); i++) {
            JSONObject x = a.optJSONObject(i);
            if (x != null && x.optBoolean("online") && !x.optBoolean("busy"))
                return x.optString("name");
        }
        for (int i = 0; i < a.length(); i++) {
            JSONObject x = a.optJSONObject(i);
            if (x != null && x.optBoolean("online")) return x.optString("name");
        }
        return "";
    }

    public void destroy() {
        close();
        io.shutdownNow();
    }
}
